package com.github.ozanaaslan.ts3jbridge.shadow.server;

import jakarta.servlet.http.HttpServletRequest;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import javax.crypto.Cipher;
import javax.crypto.CipherInputStream;
import javax.crypto.CipherOutputStream;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Files from the chat, for a while, and avatars. Whoever is on the server gets a ticket from {@link Hub} and brings the
 * file over HTTP; everybody who knows the link can get it, also with a browser. The links cannot be guessed. Nothing of
 * the files is left after a restart: they are encrypted, and their keys are only in memory.
 */
@RestController
class Shelf {

    static final int AVATAR = 200_000; // bytes; clients make them smaller themselves
    private static final Logger LOG = LoggerFactory.getLogger("shadow");
    private static final long BRING = 60 * 60_000;
    private static final int OPEN = 10; // tickets of one person
    private static final Map<String, String> KINDS = Map.ofEntries(Map.entry("png", "image/png"), Map.entry("jpg", "image/jpeg"), Map.entry("jpeg", "image/jpeg"),
            Map.entry("gif", "image/gif"), Map.entry("webp", "image/webp"), Map.entry("bmp", "image/bmp"), Map.entry("mp3", "audio/mpeg"), Map.entry("wav", "audio/wav"),
            Map.entry("ogg", "audio/ogg"), Map.entry("oga", "audio/ogg"), Map.entry("opus", "audio/ogg"), Map.entry("flac", "audio/flac"), Map.entry("m4a", "audio/mp4"),
            Map.entry("mp4", "video/mp4"), Map.entry("webm", "video/webm")); // what a browser may show; all else it only saves

    /** @param owner the member who brought it */
    record Item(String id, String owner, String name, long size, long until, SecretKeySpec key) {
        /** In a stream that can begin anywhere. Every file has a key of its own, so the counter starts at 0. */
        private Cipher cipher(long block) throws IOException {
            try {
                Cipher c = Cipher.getInstance("AES/CTR/NoPadding");
                c.init(Cipher.ENCRYPT_MODE, key, new IvParameterSpec(ByteBuffer.allocate(16).putLong(8, block).array()));
                return c;
            } catch (GeneralSecurityException e) {
                throw new IOException(e);
            }
        }
    }

    /** The file as it was brought. */
    private final class Clear extends FileSystemResource {
        private final Item item;

        Clear(Item item) {
            super(path(item));
            this.item = item;
        }

        @Override
        public boolean isFile() {
            return false; // else the web server would send what is on the disk
        }

        @Override
        public ReadableByteChannel readableChannel() throws IOException {
            return Channels.newChannel(getInputStream());
        }

        @Override
        public InputStream getInputStream() throws IOException {
            InputStream file = super.getInputStream();
            return new FilterInputStream(new CipherInputStream(file, item.cipher(0))) {
                private boolean begun;

                @Override
                public int read() throws IOException {
                    begun = true;
                    return in.read();
                }

                @Override
                public int read(byte[] b, int from, int length) throws IOException {
                    begun = true;
                    return in.read(b, from, length);
                }

                @Override
                public long skip(long n) throws IOException { // for parts of a video
                    long to = Math.clamp(n, 0, item.size);
                    if (begun) {
                        return super.skip(n);
                    }
                    begun = true;
                    file.skipNBytes(to / 16 * 16);
                    in = new CipherInputStream(file, item.cipher(to / 16));
                    in.skipNBytes(to % 16);
                    return to;
                }
            };
        }
    }

    /** Permission to bring one file. @param keep takes something small that stays, or null for a file */
    private record Ticket(Item item, BiPredicate<String, byte[]> keep, Consumer<String> done) {}

    /** Why a file is not taken. */
    static final class Full extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Full(String why) {
            super(why, null, false, false);
        }
    }

    private final Path folder;
    private final ServerSettings.Files settings;
    private final Tables.Avatars avatars;
    private final Map<String, Ticket> tickets = new ConcurrentHashMap<>(); // by the word in the address
    private final Map<String, Ticket> coming = new ConcurrentHashMap<>();
    private final Map<String, Item> items = new ConcurrentHashMap<>();

    Shelf(ServerSettings settings, Tables.Avatars avatars) throws IOException {
        this.settings = settings.files();
        this.avatars = avatars;
        folder = settings.data().resolve("files");
        Storage.folder(folder);
        try (DirectoryStream<Path> old = Files.newDirectoryStream(folder, "*.part")) {
            for (Path p : old) {
                Files.delete(p);
            }
        }
    }

    /** The largest file in bytes, 0 if there are none here. */
    long largest() {
        return settings.largest() * 1_000_000L;
    }

    String picture(String owner, long size, Consumer<String> done) {
        return ticket(owner, "", size, AVATAR, (id, picture) -> {
            boolean good = !kind(picture).isEmpty();
            if (good) {
                avatars.save(new State.Avatar(id, picture));
            }
            return good;
        }, done);
    }

    /** Takes a picture that is on the server already. @return its ID, or empty if it is none */
    String keep(byte[] picture) {
        if (picture.length > AVATAR || kind(picture).isEmpty()) {
            return "";
        }
        String id = Secrets.text(Secrets.random(18));
        avatars.save(new State.Avatar(id, picture));
        return id;
    }

    String file(String owner, String name, long size, Consumer<String> done) {
        return ticket(owner, name, size, largest(), null, done);
    }

    /**
     * @param keep takes something small that stays, with its ID; null for a file
     * @param done gets the ID once it is here, not on the thread of the hub
     * @return the word for the address
     */
    synchronized String ticket(String owner, String name, long size, long most, BiPredicate<String, byte[]> keep, Consumer<String> done) {
        long now = System.currentTimeMillis();
        if (size <= 0 || size > most) {
            throw new Full(most == 0 ? "This server takes no files." : size <= 0 ? "The file is empty."
                    : "The file is too large for this server, which takes up to " + (keep != null ? most / 1000 + " KB." : settings.largest() + " MB. Larger ones go directly from person to person, with Send Files."));
        }
        List<Ticket> open = java.util.stream.Stream.concat(tickets.values().stream(), coming.values().stream()).toList();
        if (open.stream().filter(t -> t.item.owner.equals(owner)).count() >= OPEN) {
            throw new Full("You are sending too many files at once.");
        }
        if (keep == null) {
            long all = size + open.stream().mapToLong(t -> t.item.size).sum() + items.values().stream().mapToLong(Item::size).sum();
            long mine = size + open.stream().filter(t -> t.item.owner.equals(owner)).mapToLong(t -> t.item.size).sum()
                    + items.values().stream().filter(i -> i.owner.equals(owner)).mapToLong(Item::size).sum();
            long space = settings.space() * 1_000_000L;
            if (all > space || mine > Math.max(space / 4, most)) { // nobody alone fills it
                throw new Full("There is no room on the server for this file at the moment.");
            }
        }
        String word = Secrets.text(Secrets.random(24));
        tickets.put(word, new Ticket(new Item(Secrets.text(Secrets.random(18)), owner, safe(name), size, now + BRING, new SecretKeySpec(Secrets.random(32), "AES")), keep, done));
        return word;
    }

    /** A file that is here, or null. */
    Item item(String id) {
        return items.get(id);
    }

    private Path path(Item i) {
        return folder.resolve(i.id + ".part"); // never the name from outside
    }

    /** Takes away what is too old. */
    void sweep() {
        long now = System.currentTimeMillis();
        tickets.values().removeIf(t -> t.item.until < now);
        items.values().stream().filter(i -> i.until < now).forEach(this::drop);
    }

    /** Takes away everything somebody has brought. */
    void drop(String owner) {
        tickets.values().removeIf(t -> t.item.owner.equals(owner));
        items.values().stream().filter(i -> i.owner.equals(owner)).forEach(this::drop);
    }

    private void drop(Item i) {
        try {
            Files.deleteIfExists(path(i));
            items.remove(i.id);
        } catch (IOException e) {
            LOG.debug("A file is still in use"); // the next time
        }
    }

    void dropAvatar(String id) {
        if (!id.isEmpty()) {
            avatars.findById(id).ifPresent(avatars::delete);
        }
    }

    // ---- over HTTP

    @PutMapping("/files/{word}")
    ResponseEntity<Void> bring(@PathVariable("word") String word, HttpServletRequest request) throws IOException {
        Ticket t = tickets.remove(word);
        if (t == null) {
            return ResponseEntity.notFound().build();
        }
        coming.put(word, t);
        Item i = t.item;
        Path file = path(i);
        boolean good = false;
        try (InputStream in = request.getInputStream()) {
            if (t.keep != null) {
                byte[] data = in.readNBytes((int) i.size + 1);
                good = data.length == i.size && t.keep.test(i.id, data);
            } else {
                try (OutputStream out = new CipherOutputStream(Files.newOutputStream(file), i.cipher(0))) {
                    Storage.onlyOwner(file);
                    byte[] some = new byte[1 << 16];
                    long all = 0;
                    for (int n = in.read(some); n >= 0 && all <= i.size; n = in.read(some)) {
                        all += n;
                        if (all <= i.size) {
                            out.write(some, 0, n);
                        }
                    }
                    good = all == i.size;
                }
                if (good) {
                    items.put(i.id, new Item(i.id, i.owner, i.name, i.size, System.currentTimeMillis() + Duration.ofHours(settings.hours()).toMillis(), i.key));
                }
            }
        } finally {
            coming.remove(word);
            if (!good && t.keep == null) {
                Files.deleteIfExists(file);
            }
        }
        if (!good) {
            return ResponseEntity.badRequest().build();
        }
        t.done.accept(i.id);
        return ResponseEntity.noContent().build();
    }

    /** With parts of it, if the browser asks for them, such as in the middle of a video. */
    @GetMapping("/files/{id}/{name}")
    ResponseEntity<Resource> get(@PathVariable("id") String id) {
        Item i = items.get(id);
        if (i == null || i.until < System.currentTimeMillis()) {
            return ResponseEntity.notFound().build();
        }
        String kind = KINDS.get(i.name.substring(i.name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT));
        ContentDisposition how = (kind == null ? ContentDisposition.attachment() : ContentDisposition.inline()).filename(i.name, StandardCharsets.UTF_8).build();
        return safe(ResponseEntity.ok()).header("Content-Disposition", how.toString())
                .contentType(kind == null ? MediaType.APPLICATION_OCTET_STREAM : MediaType.parseMediaType(kind)).body(new Clear(i));
    }

    @GetMapping("/avatars/{id}")
    ResponseEntity<byte[]> avatar(@PathVariable("id") String id) {
        return avatars.findById(id).map(a -> safe(ResponseEntity.ok()).contentType(MediaType.parseMediaType(kind(a.picture))).body(a.picture))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** Whatever it is, it runs nothing in a browser. */
    private static ResponseEntity.BodyBuilder safe(ResponseEntity.BodyBuilder b) {
        return b.header("X-Content-Type-Options", "nosniff").header("Referrer-Policy", "no-referrer").header("X-Robots-Tag", "noindex")
                .header("Content-Security-Policy", "default-src 'none'; img-src 'self'; media-src 'self'; style-src 'unsafe-inline'; sandbox")
                .cacheControl(CacheControl.maxAge(Duration.ofHours(1)).cachePrivate());
    }

    /** What these bytes are, or empty if it is no picture. */
    private static String kind(byte[] picture) {
        String s = new String(picture, 0, Math.min(8, picture.length), StandardCharsets.ISO_8859_1);
        return s.startsWith("\u0089PNG\r\n") ? "image/png" : s.startsWith("\u00ff\u00d8\u00ff") ? "image/jpeg" : "";
    }

    /** Only a name, never a path. */
    static String safe(String name) {
        String s = name.replaceAll("[\\p{Cntrl}\\p{Cf}\\p{Cs}<>:\"/\\\\|?*%#;]", "_").strip().replaceAll("^\\.+", "_");
        int dot = s.lastIndexOf('.');
        String end = dot > 0 && s.length() - dot <= 12 ? s.substring(dot) : "";
        s = s.length() > 100 ? s.substring(0, 100 - end.length()) + end : s;
        return s.isEmpty() ? "file" : s;
    }
}
