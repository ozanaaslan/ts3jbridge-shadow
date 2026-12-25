package com.github.ozanaaslan.ts3jbridge.shadow.server;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The whiteboards of the channels, one file for each. The messages are those of the module Whiteboard:
 * <pre>
 *   E          elements, one per line: id, version, nonce, id of the one below, JSON
 *   F          a picture: id, type, data URL
 * </pre>
 * with tabs in between. The higher version of an element wins, with the same version the lower nonce.
 */
final class Boards {

    private static final Logger LOG = LoggerFactory.getLogger("shadow");
    private static final Pattern ID = Pattern.compile("[\\w-]{1,64}");
    private static final Pattern PICTURE = Pattern.compile("([\\w-]{1,64})\t(image/(?:png|jpeg))\tdata:\\2;base64,[A-Za-z0-9+/=]+");
    private static final int MOST_ELEMENTS = 20_000;
    private static final int LARGEST_ELEMENT = 1 << 20;
    private static final long MOST_TEXT = 8L << 20;
    private static final int MOST_PICTURES = 100;
    private static final long ALL_PICTURES = 12L << 20;
    private static final int PART = 1 << 20;
    private static final long WRITE = 5_000_000_000L;
    private static final long UNUSED = 60_000_000_000L;

    private record Item(String id, long version, long nonce, String line) {
        boolean wins(Item other) {
            return other == null || version > other.version || version == other.version && nonce < other.nonce;
        }
    }

    private static final class Board {
        private final Map<String, Item> items = new LinkedHashMap<>();
        private final Map<String, String> pictures = new LinkedHashMap<>();
        private long text;
        private long data;
        private long changed; // 0: it is as in the file
        private long used;

        private String merge(List<String> lines, StringBuilder older) {
            StringBuilder news = new StringBuilder("E");
            for (String line : lines) {
                Item item = item(line);
                Item mine = item == null ? null : items.get(item.id);
                if (item != null && item.wins(mine)) {
                    long size = text + line.length() - (mine == null ? 0 : mine.line.length());
                    if (size <= MOST_TEXT && (mine != null || items.size() < MOST_ELEMENTS)) {
                        text = size;
                        items.put(item.id, item);
                        news.append('\n').append(line);
                    }
                } else if (mine != null && mine.wins(item)) {
                    older.append('\n').append(mine.line);
                }
            }
            return news.length() > 1 ? news.toString() : null;
        }

        private static Item item(String line) {
            String[] p = line.split("\t", -1);
            return p.length != 5 || !ID.matcher(p[0]).matches() || !(p[3].isEmpty() || ID.matcher(p[3]).matches()) || !p[1].matches("\\d{1,10}")
                    || !p[2].matches("-?\\d{1,10}") || p[4].length() > LARGEST_ELEMENT || !p[4].startsWith("{") ? null
                    : new Item(p[0], Long.parseLong(p[1]), Long.parseLong(p[2]), line);
        }

        private String picture(String line) {
            String id = line.substring(0, Math.max(0, line.indexOf('\t')));
            if (pictures.containsKey(id) || pictures.size() >= MOST_PICTURES || data + line.length() > ALL_PICTURES || !PICTURE.matcher(line).matches()) {
                return null;
            }
            data += line.length();
            pictures.put(id, line);
            return "F\n" + line;
        }

        /** What was deleted is kept while somebody may still have it, then it goes. */
        private void tidy() {
            items.values().removeIf(i -> i.line.contains("\"isDeleted\":true"));
            pictures.keySet().removeIf(id -> items.values().stream().noneMatch(i -> i.line.contains("\"fileId\":\"" + id + "\"")));
        }
    }

    /** @param news for the others, or null @param back what is newer here, for the sender, or null */
    record Change(String news, String back) {}

    private final Path folder;
    private final Map<Integer, Board> open = new HashMap<>();

    Boards(Path folder) {
        this.folder = folder;
        try {
            Storage.folder(folder);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot write to " + folder, e);
        }
    }

    private Path file(int channel) {
        return folder.resolve(channel + ".gz");
    }

    /** Deletes the boards of all other channels. */
    synchronized void only(Set<Integer> channels) {
        try (DirectoryStream<Path> all = Files.newDirectoryStream(folder, "*.gz")) {
            for (Path p : all) {
                String name = p.getFileName().toString();
                if (name.matches("\\d{1,9}\\.gz") && !channels.contains(Integer.parseInt(name.substring(0, name.length() - 3)))) {
                    Files.delete(p);
                }
            }
        } catch (IOException e) {
            LOG.warn("Old whiteboards could not be deleted: {}", e.toString());
        }
    }

    synchronized void delete(int channel) {
        open.remove(channel);
        try {
            Files.deleteIfExists(file(channel));
        } catch (IOException e) {
            LOG.warn("A whiteboard could not be deleted: {}", e.toString()); // it goes with the next start
        }
    }

    private Board board(int channel) throws IOException {
        Board b = open.get(channel);
        if (b == null) {
            b = new Board();
            if (Files.exists(file(channel))) {
                try (BufferedReader in = new BufferedReader(new InputStreamReader(new GZIPInputStream(Files.newInputStream(file(channel))), StandardCharsets.UTF_8))) {
                    for (String line = in.readLine(); line != null; line = in.readLine()) {
                        if (line.startsWith("F\t")) {
                            b.picture(line.substring(2));
                        } else {
                            b.merge(List.of(line), new StringBuilder());
                        }
                    }
                }
            }
            open.put(channel, b);
        }
        b.used = System.nanoTime();
        return b;
    }

    /** Everything on it, as messages. */
    synchronized List<String> all(int channel) throws IOException {
        Board b = board(channel);
        List<String> parts = new ArrayList<>();
        b.pictures.values().forEach(p -> parts.add("F\n" + p));
        StringBuilder s = new StringBuilder("E");
        for (Item i : b.items.values()) {
            s.append('\n').append(i.line);
            if (s.length() > PART) {
                parts.add(s.toString());
                s = new StringBuilder("E");
            }
        }
        if (s.length() > 1) {
            parts.add(s.toString());
        }
        return parts;
    }

    synchronized Change change(int channel, String message) throws IOException {
        List<String> lines = List.of(message.split("\n", -1));
        Board b = board(channel);
        StringBuilder older = new StringBuilder("E");
        String news = lines.get(0).equals("E") ? b.merge(lines.subList(1, lines.size()), older) : lines.get(0).equals("F") && lines.size() == 2 ? b.picture(lines.get(1)) : null;
        if (news != null && b.changed == 0) {
            b.changed = System.nanoTime() | 1;
        }
        return new Change(news, older.length() > 1 ? older.toString() : null);
    }

    /** Writes what has changed. */
    synchronized void tick() {
        long now = System.nanoTime();
        for (var e : List.copyOf(open.entrySet())) {
            Board b = e.getValue();
            boolean unused = now - b.used > UNUSED;
            if (b.changed != 0 && (unused || now - b.changed > WRITE)) {
                write(e.getKey(), b, unused);
            }
            if (unused && b.changed == 0) {
                open.remove(e.getKey());
            }
        }
    }

    synchronized void stop() {
        open.forEach((channel, b) -> {
            if (b.changed != 0) {
                write(channel, b, true);
            }
        });
        open.clear();
    }

    private void write(int channel, Board b, boolean last) {
        if (last) {
            b.tidy();
        }
        Path fresh = folder.resolve(channel + ".new");
        try {
            try (Writer out = new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(fresh)), StandardCharsets.UTF_8)) {
                for (String p : b.pictures.values()) {
                    out.append("F\t").append(p).append('\n');
                }
                for (Item i : b.items.values()) {
                    out.append(i.line).append('\n');
                }
            }
            Storage.onlyOwner(fresh);
            Files.move(fresh, file(channel), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            b.changed = 0;
        } catch (IOException e) {
            LOG.error("A whiteboard could not be saved, trying again: {}", e.toString());
            b.changed = System.nanoTime() | 1;
        }
    }
}
