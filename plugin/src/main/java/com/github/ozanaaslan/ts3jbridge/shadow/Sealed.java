package com.github.ozanaaslan.ts3jbridge.shadow;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.NamedParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.security.spec.XECPrivateKeySpec;
import java.security.spec.XECPublicKeySpec;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * End-to-end encryption between two people on a server, which passes on what it cannot read. Everybody has an X25519 key
 * beside their identity and signs it with that; the ID of a member is the hash of the identity, so the server cannot
 * put another key in its place. Each message has a fresh key too: it is made of that one and of the two lasting ones, so
 * only the receiver can read it and only the sender can have written it.
 */
final class Sealed {

    /** What others need to write to somebody. @param key the identity @param box the X25519 key and its signature, with a dot between */
    record Card(String key, String box) {}

    private static final int CHUNK = 1 << 16;
    private static final int TAG = 16;
    private static final byte[] BASE = new byte[32];
    private static final SecureRandom RANDOM = new SecureRandom();

    static {
        BASE[0] = 9;
    }

    private Sealed() {}

    // ---- X25519, with keys as 32 bytes

    static byte[] random(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return b;
    }

    static byte[] agree(byte[] secret, byte[] open) throws GeneralSecurityException {
        byte[] turned = open.clone();
        for (int i = 0; i < 16; i++) {
            byte b = turned[i];
            turned[i] = turned[31 - i];
            turned[31 - i] = b;
        }
        turned[0] &= 0x7f;
        KeyFactory f = KeyFactory.getInstance("X25519");
        PrivateKey mine = f.generatePrivate(new XECPrivateKeySpec(NamedParameterSpec.X25519, secret));
        KeyAgreement a = KeyAgreement.getInstance("X25519");
        a.init(mine);
        a.doPhase(f.generatePublic(new XECPublicKeySpec(NamedParameterSpec.X25519, new BigInteger(1, turned))), true); // refuses keys that give nothing
        return a.generateSecret();
    }

    static byte[] open(byte[] secret) throws GeneralSecurityException {
        return agree(secret, BASE);
    }

    static byte[] hmac(byte[] key, byte[]... parts) throws GeneralSecurityException {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(key, "HmacSHA256"));
        for (byte[] p : parts) {
            m.update(p);
        }
        return m.doFinal();
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    // ---- cards

    static Card card(Identity me) throws IOException {
        try {
            String box = Identity.text(open(me.box()));
            return new Card(me.key(), box + "." + me.sign("shadow-box|" + box));
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
    }

    /** The X25519 key on this card, if it really belongs to this member. */
    private static byte[] check(Card card, String member) throws GeneralSecurityException {
        byte[] key = Identity.bytes(card.key);
        String[] box = card.box.split("\\.");
        Signature s = Signature.getInstance("Ed25519");
        s.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(key)));
        s.update(bytes("shadow-box|" + box[0]));
        byte[] open = Identity.bytes(box[0]);
        if (!Identity.hash(key).equals(member) || open.length != 32 || !s.verify(Identity.bytes(box[1]))) {
            throw new GeneralSecurityException("The key does not belong to this person");
        }
        return open;
    }

    // ---- messages

    private static byte[] key(byte[] once, byte[] lasting, byte[] fresh, String from, String to) throws GeneralSecurityException {
        byte[] both = ByteBuffer.allocate(once.length + lasting.length).put(once).put(lasting).array();
        return hmac(hmac(bytes("shadow-chat-1"), both), fresh, bytes("|" + from + "|" + to), new byte[] {1}); // HKDF with one block
    }

    static String seal(Identity me, Card card, String to, String text) throws IOException {
        try {
            byte[] theirs = check(card, to);
            byte[] once = random(32);
            byte[] fresh = open(once);
            byte[] key = key(agree(once, theirs), agree(me.box(), theirs), fresh, me.member(), to);
            byte[] body = gcm(Cipher.ENCRYPT_MODE, key, 0, true, pad(bytes(text)));
            return Identity.text(ByteBuffer.allocate(32 + body.length).put(fresh).put(body).array());
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IOException("The message could not be encrypted: " + e.getMessage(), e);
        }
    }

    static String open(Identity me, Card card, String from, String sealed) throws IOException {
        try {
            byte[] all = Identity.bytes(sealed);
            byte[] fresh = Arrays.copyOf(all, 32);
            byte[] theirs = check(card, from);
            byte[] key = key(agree(me.box(), fresh), agree(me.box(), theirs), fresh, from, me.member());
            byte[] plain = gcm(Cipher.DECRYPT_MODE, key, 0, true, Arrays.copyOfRange(all, 32, all.length));
            int length = ByteBuffer.wrap(plain).getInt();
            return new String(plain, 4, length, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IOException("The message could not be decrypted", e);
        }
    }

    /** So that the length tells little. */
    static byte[] pad(byte[] text) {
        return ByteBuffer.allocate((text.length + 4 + 127) / 128 * 128).putInt(text.length).put(text).array();
    }

    /** Every key is used for one message or file only, so the number of the piece is enough as a nonce. */
    private static byte[] gcm(int mode, byte[] key, long piece, boolean last, byte[] body) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG * 8, ByteBuffer.allocate(12).putInt(last ? 1 : 0).putLong(piece).array()));
        return c.doFinal(body);
    }

    // ---- files, in pieces

    static long sealedSize(long size) {
        return size + (Math.max(0, size - 1) / CHUNK + 1) * TAG;
    }

    /** How large the file was before. */
    static long openSize(long sealed) {
        return Math.max(0, sealed - (Math.max(0, sealed - 1) / (CHUNK + TAG) + 1) * TAG);
    }

    static void seal(byte[] key, Path from, Path to) throws IOException {
        pieces(Cipher.ENCRYPT_MODE, key, from, to, CHUNK);
    }

    static void open(byte[] key, Path from, Path to) throws IOException {
        pieces(Cipher.DECRYPT_MODE, key, from, to, CHUNK + TAG);
    }

    private static void pieces(int mode, byte[] key, Path from, Path to, int length) throws IOException {
        boolean good = false;
        try (InputStream in = Files.newInputStream(from); OutputStream out = Files.newOutputStream(to)) {
            byte[] now = in.readNBytes(length);
            for (long i = 0; ; i++) {
                byte[] next = in.readNBytes(length);
                out.write(gcm(mode, key, i, next.length == 0, now)); // the last one is marked, so nothing can be cut off
                if (next.length == 0) {
                    break;
                }
                now = next;
            }
            good = true;
        } catch (GeneralSecurityException e) {
            throw new IOException("The file is damaged or was changed on the way.", e);
        } finally {
            if (!good) {
                Files.deleteIfExists(to);
            }
        }
    }
}
