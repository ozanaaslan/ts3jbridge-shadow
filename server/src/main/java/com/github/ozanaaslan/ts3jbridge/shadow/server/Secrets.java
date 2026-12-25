package com.github.ozanaaslan.ts3jbridge.shadow.server;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/** Keys, signatures and passwords. */
final class Secrets {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int ROUNDS = 100_000;

    private Secrets() {}

    static byte[] random(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return b;
    }

    static String text(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static byte[] bytes(String text) {
        return Base64.getUrlDecoder().decode(text);
    }

    static String hash(byte[] bytes) {
        try {
            return text(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static String hash(String text) {
        return hash(text.getBytes(StandardCharsets.UTF_8));
    }

    /** Whether the owner of this Ed25519 key signed the text. */
    static boolean signed(byte[] key, String text, byte[] signature) {
        try {
            Signature s = Signature.getInstance("Ed25519");
            s.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(key)));
            s.update(text.getBytes(StandardCharsets.UTF_8));
            return s.verify(signature);
        } catch (GeneralSecurityException | RuntimeException e) {
            return false;
        }
    }

    static String password(String plain) {
        byte[] salt = random(16);
        return text(salt) + "." + text(stretch(plain, salt));
    }

    static boolean matches(String plain, String stored) {
        String[] p = stored.split("\\.");
        return p.length == 2 && MessageDigest.isEqual(bytes(p[1]), stretch(plain, bytes(p[0])));
    }

    /** What clients make of the password of an encrypted channel for the server, see ChannelKey there. The other half is not made here. */
    static String word(String password, String salt) {
        try {
            return text(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(new PBEKeySpec(java.text.Normalizer.normalize(password, java.text.Normalizer.Form.NFC).toCharArray(),
                    salt.getBytes(StandardCharsets.US_ASCII), 600_000, 256)).getEncoded());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static boolean same(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] stretch(String plain, byte[] salt) {
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(new PBEKeySpec(plain.toCharArray(), salt, ROUNDS, 256)).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
