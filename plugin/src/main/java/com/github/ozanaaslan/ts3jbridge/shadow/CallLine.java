package com.github.ozanaaslan.ts3jbridge.shadow;

import com.github.ozanaaslan.ts3jbridge.direct.Line;
import com.github.ozanaaslan.ts3jbridge.direct.Person;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * A connection of a call, encrypted once more with keys that exist only for this call: both sides make a new X25519 key,
 * send its open half, and forget everything when the call ends. Nothing of it is written down, so a recorded call cannot be
 * read later, not even with the lasting keys of both. Whoever sits in between would have to use other keys, so both
 * would see different numbers in {@link #number()}.
 */
final class CallLine implements Line {

    private static final String HELLO = "key|1|";
    private static final int TAG = 128;

    private final Line line;
    private final String number;
    private final SecretKeySpec mySound;
    private final SecretKeySpec theirSound;
    private final SecretKeySpec myNotes;
    private final SecretKeySpec theirNotes;
    private final AtomicLong sounds = new AtomicLong();
    private long written;
    private long read;

    private CallLine(Line line, byte[] root, byte[] mine, byte[] theirs) throws GeneralSecurityException {
        this.line = line;
        boolean first = Arrays.compareUnsigned(mine, theirs) < 0;
        byte[] a = first ? mine : theirs;
        byte[] b = first ? theirs : mine;
        String me = first ? "a" : "b";
        String other = first ? "b" : "a";
        mySound = key(root, "sound " + me, a, b);
        theirSound = key(root, "sound " + other, a, b);
        myNotes = key(root, "notes " + me, a, b);
        theirNotes = key(root, "notes " + other, a, b);
        byte[] digits = Sealed.hmac(root, bytes("number"), a, b);
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            text.append(i == 0 ? "" : " ").append(String.format("%05d", (ByteBuffer.wrap(digits, i * 4, 4).getInt() & 0xffffffffL) % 100_000));
        }
        number = text.toString();
    }

    /**
     * Agrees on the keys; blocks until the other side has answered.
     *
     * @param call the number of the call, which goes into the keys
     */
    static CallLine begin(Line line, String call) throws IOException {
        byte[] secret = Sealed.random(32);
        try {
            byte[] mine = Sealed.open(secret);
            line.write(bytes(HELLO + Identity.text(mine)));
            byte[] answer = line.read();
            String hello = answer.length > 200 ? "" : new String(answer, StandardCharsets.UTF_8);
            byte[] theirs = hello.startsWith(HELLO) ? Identity.bytes(hello.substring(HELLO.length())) : new byte[0];
            if (theirs.length != 32 || Arrays.equals(mine, theirs)) {
                throw new IOException("The other side has another version of Shadow");
            }
            byte[] shared = Sealed.agree(secret, theirs);
            byte[] root = Sealed.hmac(bytes("shadow-call-1|" + call), shared);
            Arrays.fill(shared, (byte) 0);
            CallLine made = new CallLine(line, root, mine, theirs);
            Arrays.fill(root, (byte) 0);
            return made;
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IOException("The keys for this call could not be made", e);
        } finally {
            Arrays.fill(secret, (byte) 0);
        }
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static SecretKeySpec key(byte[] root, String use, byte[] a, byte[] b) throws GeneralSecurityException {
        return new SecretKeySpec(Sealed.hmac(root, bytes(use), a, b), "AES");
    }

    private static byte[] gcm(int mode, SecretKeySpec key, long count, byte[] from, int at) throws IOException {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(mode, key, new GCMParameterSpec(TAG, ByteBuffer.allocate(12).putInt(0).putLong(count).array()));
            return c.doFinal(from, at, from.length - at);
        } catch (GeneralSecurityException e) {
            throw new IOException("Not from this call", e);
        }
    }

    /** The same for both sides if nobody is in between. */
    String number() {
        return number;
    }

    @Override
    public Person person() {
        return line.person();
    }

    /** From one thread only. */
    @Override
    public void write(byte[] message) throws IOException {
        line.write(gcm(Cipher.ENCRYPT_MODE, myNotes, written++, message, 0));
    }

    /** From one thread only. They arrive in order, so nothing can be left out, repeated or changed. */
    @Override
    public byte[] read() throws IOException {
        return gcm(Cipher.DECRYPT_MODE, theirNotes, read++, line.read(), 0);
    }

    @Override
    public void send(byte[] small) throws IOException {
        long count = sounds.getAndIncrement();
        byte[] body = gcm(Cipher.ENCRYPT_MODE, mySound, count, small, 0);
        line.send(ByteBuffer.allocate(8 + body.length).putLong(count).put(body).array());
    }

    /** What does not belong to this call is left out. */
    @Override
    public byte[] receive() throws IOException {
        while (true) {
            byte[] packet = line.receive();
            if (packet.length > 8) {
                try {
                    return gcm(Cipher.DECRYPT_MODE, theirSound, ByteBuffer.wrap(packet).getLong(), packet, 8);
                } catch (IOException e) {
                    // damaged, or not from the other side
                }
            }
        }
    }

    @Override
    public void close() {
        line.close();
    }
}
