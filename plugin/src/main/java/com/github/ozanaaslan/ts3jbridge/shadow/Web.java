package com.github.ozanaaslan.ts3jbridge.shadow;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.function.DoubleConsumer;

/** Files to and from a Shadow server, over HTTPS with the certificate that is remembered for it. All of it blocks. */
final class Web implements AutoCloseable {

    private final String base;
    private final HttpClient client;

    Web(Address address, String known) throws IOException {
        base = "https://" + Tunnels.way(address);
        try {
            client = HttpClient.newBuilder().sslContext(Trust.context(known, seen -> { })).connectTimeout(Duration.ofSeconds(10)).build();
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
    }

    static String link(Address address, String id, String name) {
        return "https://" + address + "/files/" + id + "/" + URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** @param progress gets 0 to 1 */
    void bring(String word, Path file, DoubleConsumer progress) throws IOException {
        long size = Files.size(file);
        HttpRequest.BodyPublisher body = HttpRequest.BodyPublishers.fromPublisher(HttpRequest.BodyPublishers.ofInputStream(() -> {
            try {
                return new FilterInputStream(Files.newInputStream(file)) {
                    private long done;

                    @Override
                    public int read(byte[] b, int from, int length) throws IOException {
                        int n = super.read(b, from, length);
                        done += Math.max(0, n);
                        progress.accept(Math.min(1, (double) done / size));
                        return n;
                    }
                };
            } catch (IOException e) {
                return InputStream.nullInputStream(); // the server then says no
            }
        }), size);
        HttpResponse<Void> r = ask(HttpRequest.newBuilder(URI.create(base + "/files/" + word)).PUT(body).build(), HttpResponse.BodyHandlers.discarding());
        if (r.statusCode() != 204) {
            throw new IOException("the server did not take it (" + r.statusCode() + ")");
        }
    }

    /** @param path such as /avatars/x @param most bytes */
    void get(String path, Path to, long most, DoubleConsumer progress) throws IOException {
        HttpResponse<InputStream> r = ask(HttpRequest.newBuilder(URI.create(base + path)).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        long size = r.headers().firstValueAsLong("content-length").orElse(-1);
        boolean good = false;
        try (InputStream in = r.body()) {
            if (r.statusCode() != 200) {
                throw new IOException(r.statusCode() == 404 ? "It is not on the server any more." : "The server answered " + r.statusCode() + ".");
            }
            try (OutputStream out = Files.newOutputStream(to)) {
                byte[] some = new byte[1 << 16];
                long all = 0;
                for (int n = in.read(some); n >= 0; n = in.read(some)) {
                    all += n;
                    if (all > most) {
                        throw new IOException("It is larger than the server said.");
                    }
                    out.write(some, 0, n);
                    progress.accept(size > 0 ? (double) all / size : 0);
                }
                good = size < 0 || all == size;
            }
            if (!good) {
                throw new IOException("Only a part of it arrived.");
            }
        } finally {
            if (!good) {
                Files.deleteIfExists(to);
            }
        }
    }

    private <T> HttpResponse<T> ask(HttpRequest request, HttpResponse.BodyHandler<T> body) throws IOException {
        try {
            return client.send(request, body);
        } catch (InterruptedException e) {
            throw new IOException("stopped", e);
        }
    }

    @Override
    public void close() {
        client.shutdownNow();
    }
}
