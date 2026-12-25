package com.github.ozanaaslan.ts3jbridge.shadow;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * What the password of a channel is good for. Two halves are made of it: a word that proves to the server that somebody
 * knows the password, and a key that the server never gets. With the key everything in the channel is encrypted from person
 * to person: sound, chat, files, and what modules send. Everybody has their own keys made of it, by their member ID, so the
 * server cannot pass something off as from another person. Whoever knows the password could.
 *
 * <p>The server could try out passwords against the word, so a short one protects only against people who do not try.
 */
final class ChannelKey {

    /** As in the server and in the web panel. */
    private static final int ROUNDS = 600_000;
    static final int SOUND = 3; // the first byte of a packet
    private static final int HEAD = 1 + 8 + 4;
    private static final int TAG = 16;
    private static final int NONCE = 12;

    private final String word;
    private final byte[] secret;
    private final long start = ByteBuffer.wrap(Sealed.random(8)).getLong(); // of this key object, for the sound
    private final AtomicInteger count = new AtomicInteger();
    private final Map<String, SecretKeySpec> keys = new ConcurrentHashMap<>();

    /** Takes about half a second. */
    ChannelKey(String password, String salt) throws GeneralSecurityException {
        PBEKeySpec spec = new PBEKeySpec(Normalizer.normalize(password, Normalizer.Form.NFC).toCharArray(), salt.getBytes(StandardCharsets.US_ASCII), ROUNDS, 512);
        byte[] both = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        word = Identity.text(Arrays.copyOf(both, 32));
        secret = Arrays.copyOfRange(both, 32, 64);
    }

    static String salt() {
        return Identity.text(Sealed.random(16));
    }

    /** For the server. */
    String word() {
        return word;
    }

    private Cipher cipher(int mode, String use, byte[] nonce) throws GeneralSecurityException {
        if (keys.size() > 2000) {
            keys.clear();
        }
        SecretKeySpec key = keys.get(use);
        if (key == null) {
            key = new SecretKeySpec(Sealed.hmac(secret, use.getBytes(StandardCharsets.UTF_8)), "AES");
            keys.put(use, key);
        }
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, key, new GCMParameterSpec(TAG * 8, nonce));
        return c;
    }

    // ---- sound: short packets, so the nonce is a number, and each start has a key of its own

    byte[] sealSound(String from, byte[] packet) throws GeneralSecurityException {
        int number = count.incrementAndGet();
        if (number < 0) {
            throw new GeneralSecurityException("This key was used too often");
        }
        byte[] body = cipher(Cipher.ENCRYPT_MODE, "sound|" + from + "|" + start, nonce(number)).doFinal(packet);
        return ByteBuffer.allocate(HEAD + body.length).put((byte) SOUND).putLong(start).putInt(number).put(body).array();
    }

    static boolean isSound(byte[] packet) {
        return packet.length > HEAD + TAG && packet[0] == SOUND;
    }

    byte[] openSound(String from, byte[] sealed) throws GeneralSecurityException {
        ByteBuffer b = ByteBuffer.wrap(sealed);
        return cipher(Cipher.DECRYPT_MODE, "sound|" + from + "|" + b.getLong(1), nonce(b.getInt(9))).doFinal(sealed, HEAD, sealed.length - HEAD);
    }

    private static byte[] nonce(int number) {
        return ByteBuffer.allocate(NONCE).putInt(number).array();
    }

    // ---- everything else

    /** @param use what it is for, such as "chat"; the other side has to say the same */
    byte[] seal(String use, String from, byte[] plain) throws GeneralSecurityException {
        byte[] nonce = Sealed.random(NONCE);
        byte[] body = cipher(Cipher.ENCRYPT_MODE, use + "|" + from, nonce).doFinal(plain);
        return ByteBuffer.allocate(NONCE + body.length).put(nonce).put(body).array();
    }

    byte[] open(String use, String from, byte[] sealed) throws GeneralSecurityException {
        if (sealed.length < NONCE + TAG) {
            throw new GeneralSecurityException("Too short");
        }
        return cipher(Cipher.DECRYPT_MODE, use + "|" + from, Arrays.copyOf(sealed, NONCE)).doFinal(sealed, NONCE, sealed.length - NONCE);
    }

    String sealText(String from, String text) throws GeneralSecurityException {
        return Identity.text(seal("chat", from, Sealed.pad(text.getBytes(StandardCharsets.UTF_8))));
    }

    String openText(String from, String sealed) throws GeneralSecurityException {
        try {
            byte[] plain = open("chat", from, Identity.bytes(sealed));
            return new String(plain, 4, ByteBuffer.wrap(plain).getInt(), StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            throw new GeneralSecurityException(e);
        }
    }

    /** The way of the sound through a server. It is encrypted while the user is in a channel with a key. */
    static final class Veil implements Voice.Way {

        /** @param secret whether nothing may go out in the open @param key null: not known @param me the own member ID */
        record Now(boolean secret, ChannelKey key, String me) {}

        private final Voice.Way way;
        private final java.util.function.IntFunction<String> members;
        private volatile Now now = new Now(true, null, ""); // until it is known where the user is

        /** @param members the member ID to a number, or null */
        Veil(Voice.Way way, java.util.function.IntFunction<String> members) {
            this.way = way;
            this.members = members;
        }

        void now(Now value) {
            now = value;
        }

        @Override
        public void send(byte[] packet) throws java.io.IOException {
            Now n = now;
            if (!n.secret) {
                way.send(packet);
            } else if (n.key != null) {
                try {
                    way.send(n.key.sealSound(n.me, packet));
                } catch (GeneralSecurityException e) {
                    throw new java.io.IOException(e);
                }
            }
        }

        @Override
        public Voice.Packet receive() throws java.io.IOException {
            while (true) {
                Voice.Packet p = way.receive();
                Now n = now;
                boolean sealed = isSound(p.data());
                if (!n.secret && !sealed) {
                    return p;
                }
                String from = members.apply(p.from());
                if (n.secret && sealed && n.key != null && from != null) {
                    try {
                        return new Voice.Packet(p.from(), n.key.openSound(from, p.data()));
                    } catch (GeneralSecurityException e) {
                        // with another password, or not from this person
                    }
                }
            }
        }
    }
}
