package com.github.ozanaaslan.ts3jbridge.shadow.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * A certificate made at the first start. Clients remember it, like TeamSpeak does with its servers, and warn if it
 * changes: so whoever moves the server takes this file along.
 */
final class Certificate {

    private static final String WORD = "shadow"; // a key store needs one; what protects the key are the rights of the file

    private Certificate() {}

    static Map<String, Object> properties(Path data) throws IOException {
        Path file = data.resolve("certificate.p12").toAbsolutePath();
        if (!Files.exists(file)) {
            make(file);
        }
        return Map.of("server.ssl.key-store", file.toUri().toString(), "server.ssl.key-store-password", WORD, "server.ssl.key-store-type", "PKCS12",
                "server.ssl.key-alias", "shadow", "server.ssl.enabled-protocols", "TLSv1.3");
    }

    private static void make(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        Path tool = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool");
        Process p = new ProcessBuilder(List.of(tool.toString(), "-genkeypair", "-alias", "shadow", "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "36500",
                "-dname", "CN=Shadow server", "-storetype", "PKCS12", "-storepass", WORD, "-keystore", file.toString())).redirectErrorStream(true).start();
        p.getOutputStream().close();
        String said = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        try {
            if (!p.waitFor(60, TimeUnit.SECONDS) || p.exitValue() != 0) {
                p.destroyForcibly();
                throw new IOException(said.strip());
            }
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
        Storage.onlyOwner(file);
    }
}
