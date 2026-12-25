package com.github.ozanaaslan.ts3jbridge.shadow;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;

/**
 * Who the user is on Shadow servers: an Ed25519 key of their own. TeamSpeak does not let plugins sign with its identity, so
 * servers get the unique ID from there only as a claim, which somebody with the right can confirm.
 */
final class Identity {

    private final byte[] publicKey;
    private final PrivateKey privateKey;

    private Identity(byte[] publicKey, PrivateKey privateKey) {
        this.publicKey = publicKey;
        this.privateKey = privateKey;
    }

    static Identity in(Path file) throws IOException {
        try {
            if (Files.exists(file)) {
                String[] lines = Files.readString(file).split("\\R");
                return new Identity(bytes(lines[0]), KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(bytes(lines[1]))));
            }
            KeyPair pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path fresh = file.resolveSibling(file.getFileName() + ".new");
            Files.writeString(fresh, text(pair.getPublic().getEncoded()) + "\n" + text(pair.getPrivate().getEncoded()) + "\n");
            if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.setPosixFilePermissions(fresh, PosixFilePermissions.fromString("rw-------"));
            }
            Files.move(fresh, file, StandardCopyOption.ATOMIC_MOVE);
            return new Identity(pair.getPublic().getEncoded(), pair.getPrivate());
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IOException("The identity for Shadow servers cannot be read: " + e.getMessage(), e);
        }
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

    String key() {
        return text(publicKey);
    }

    /** How servers call this person. */
    String member() {
        return hash(publicKey);
    }

    /** The secret X25519 key that belongs to this identity, for {@link Sealed}. Made of it, so there is only one file to keep. */
    byte[] box() throws GeneralSecurityException {
        return Sealed.hmac(privateKey.getEncoded(), "shadow-box-1".getBytes(StandardCharsets.UTF_8));
    }

    String sign(String text) throws IOException {
        try {
            Signature s = Signature.getInstance("Ed25519");
            s.initSign(privateKey);
            s.update(text.getBytes(StandardCharsets.UTF_8));
            return text(s.sign());
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
    }
}
