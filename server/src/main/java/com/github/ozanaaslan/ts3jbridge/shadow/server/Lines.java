package com.github.ozanaaslan.ts3jbridge.shadow.server;

import jakarta.websocket.CloseReason;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.Session;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the modules of the clients send each other in a channel: video, boards, sounds. The sender uploads it once. It has a
 * web socket of its own for each person, so it never holds up the voice, and nobody who is slow holds up the others.
 *
 * <p>The first message is the word that the server gave to the client over its other connection. Then the client says with
 * {"in": [kinds]} what it takes part in. The server says who else does, {"t": "people"}, before anything of them arrives,
 * and how much still waits for whom, {"t": "waiting"}. A binary message to the server is: length of the kind, the kind, how
 * many people (0 for all), their numbers, and the data; from the server: length of the kind, the kind, who sent it, and the data.
 */
final class Lines {

    static final String PATH = "/shadow/line";
    private static final String BOARD = "whiteboard"; // the server itself takes part in it as number 0, see Boards
    private static final Logger LOG = LoggerFactory.getLogger("shadow");
    private static final int LONGEST = 8 << 20;
    private static final long WAITING = 24 << 20;
    private static final int KINDS = 10;
    private static final int LITTLE = 512; // kbit/s for those who may not share a video
    private static final long VALID = TimeUnit.SECONDS.toNanos(30);
    private static final Object END = new Object();

    private record Ticket(Hub.Guest guest, long until) {}

    private final Hub hub;
    private final JsonMapper json = JsonMapper.builder().build();
    private final Map<String, Ticket> tickets = new ConcurrentHashMap<>();
    private final Map<Integer, Line> lines = new ConcurrentHashMap<>(); // by the number of the guest
    private final AtomicLong serials = new AtomicLong();
    private int ticks;

    Lines(Hub hub) {
        this.hub = hub;
    }

    /** The word with which this guest can open a line, once. */
    String word(Hub.Guest g) {
        String word = Secrets.text(Secrets.random(24));
        tickets.values().removeIf(t -> t.guest == g || t.until - System.nanoTime() < 0);
        tickets.put(word, new Ticket(g, System.nanoTime() + VALID));
        return word;
    }

    Line line() {
        return new Line();
    }

    /** Ten times a second. */
    synchronized void tick() {
        ticks++;
        for (Line l : lines.values()) {
            if (l.guest.gone()) {
                l.end();
            } else if (ticks % 10 == 0) {
                l.rate = rate(l.guest);
            }
        }
        lines.values().removeIf(l -> l.guest.gone());
        look();
        if (ticks % 2 == 0) {
            lines.values().forEach(this::waiting);
        }
    }

    private int rate(Hub.Guest g) {
        return Math.max(LITTLE, hub.video(g) * 3 / 2); // with the smaller picture for slow people, previews and what is packed around it
    }

    /** Tells everybody who takes part in the same as they do, if that is different now. */
    private void look() {
        record Where(int channel, String kind) {}
        Map<Where, List<Line>> all = new LinkedHashMap<>();
        for (Line l : lines.values()) {
            int channel = l.guest.channel();
            if (channel != l.where) { // begins again there, when the client says so
                l.where = channel;
                l.kinds.clear();
                l.told.clear();
            }
            l.kinds.keySet().forEach(k -> all.computeIfAbsent(new Where(channel, k), x -> new ArrayList<>()).add(l));
        }
        all.forEach((where, in) -> {
            for (Line l : in) {
                Map<Integer, Long> now = new LinkedHashMap<>();
                in.forEach(o -> {
                    Long serial = o.kinds.get(where.kind);
                    if (o != l && serial != null) {
                        now.put(o.guest.id(), serial);
                    }
                });
                Told told = new Told(where.channel, now);
                boolean begins = l.again.remove(where.kind);
                if (!told.equals(l.told.put(where.kind, told)) | begins) {
                    l.text(Map.of("server", begins && where.kind.equals(BOARD), "t", "people", "kind", where.kind, "channel", where.channel, "people", in.stream().filter(o -> now.containsKey(o.guest.id()))
                            .map(o -> Map.of("id", o.guest.id(), "serial", now.get(o.guest.id()), "member", o.guest.member(), "name", o.guest.name(), "teamSpeak", o.guest.teamSpeak())).toList()));
                }
            }
        });
    }

    /** Tells who sends something how much of it did not go out yet. */
    private void waiting(Line l) {
        long now = System.nanoTime();
        l.targets.values().removeIf(at -> now - at > 3_000_000_000L);
        Map<Integer, Long> all = new LinkedHashMap<>();
        for (int id : l.targets.keySet()) {
            Line to = lines.get(id);
            long bytes = to == null ? 0 : to.waiting.get();
            if (bytes > 0) {
                all.put(id, bytes);
            }
        }
        if (!all.isEmpty() || l.reported) {
            l.reported = !all.isEmpty();
            l.text(Map.of("t", "waiting", "to", all));
        }
    }

    void stop() {
        lines.values().forEach(Line::end);
        lines.clear();
    }

    private record Told(int channel, Map<Integer, Long> people) {}

    /** The line of one person. */
    final class Line extends Endpoint {
        private final LinkedBlockingQueue<Object> out = new LinkedBlockingQueue<>();
        private final AtomicLong waiting = new AtomicLong(); // bytes
        private final Map<String, Long> kinds = new ConcurrentHashMap<>(); // and when they began, as a number that goes up
        private final Map<String, Told> told = new ConcurrentHashMap<>();
        private final Set<String> again = ConcurrentHashMap.newKeySet(); // wants to hear who is there, even if nothing is new
        private final Map<Integer, Long> targets = new ConcurrentHashMap<>();
        private ByteArrayOutputStream in = new ByteArrayOutputStream();
        private volatile Session session;
        private volatile Hub.Guest guest;
        private volatile int rate = LITTLE;
        private boolean reported;
        private long asked; // for a board
        private int where; // the channel of the kinds; guarded by the class around
        private double free;
        private long last = System.nanoTime();

        @Override
        public void onOpen(Session s, EndpointConfig config) {
            session = s;
            s.setMaxTextMessageBufferSize(4096);
            s.setMaxIdleTimeout(45_000);
            s.addMessageHandler(String.class, (MessageHandler.Whole<String>) this::said);
            s.addMessageHandler(ByteBuffer.class, (MessageHandler.Partial<ByteBuffer>) this::part);
            Thread.ofVirtual().name("shadow-line").start(this::write);
        }

        private void write() {
            try {
                while (true) {
                    Object next = out.poll(10, TimeUnit.SECONDS);
                    if (next == END || guest == null || next == null && !session.isOpen()) {
                        session.close(new CloseReason(CloseReason.CloseCodes.NORMAL_CLOSURE, ""));
                        return;
                    }
                    if (next instanceof byte[] data) {
                        session.getBasicRemote().sendBinary(ByteBuffer.wrap(data));
                        waiting.addAndGet(-data.length);
                    } else if (next instanceof String text) {
                        session.getBasicRemote().sendText(text);
                    }
                }
            } catch (IOException | InterruptedException | IllegalStateException e) {
                gone();
                try {
                    session.close();
                } catch (IOException x) {
                    // it is
                }
            }
        }

        private void text(Map<String, Object> m) {
            out.add(json.writeValueAsString(m));
        }

        private void end() {
            out.add(END);
        }

        private void gone() {
            Hub.Guest g = guest;
            if (g != null) {
                lines.remove(g.id(), this);
            }
            end();
        }

        @Override
        public void onClose(Session s, CloseReason reason) {
            gone();
        }

        @Override
        public void onError(Session s, Throwable t) {
            gone();
        }

        private void said(String text) {
            if (guest == null) {
                Ticket t = tickets.remove(text);
                if (t == null || t.until - System.nanoTime() < 0 || t.guest.gone()) {
                    end();
                    return;
                }
                rate = rate(t.guest);
                free = most();
                where = t.guest.channel();
                guest = t.guest;
                Line old = lines.put(guest.id(), this);
                if (old != null) {
                    old.end();
                }
                text(Map.of("t", "ready"));
                return;
            }
            try {
                JsonNode list = json.readTree(text).path("in");
                Set<String> now = new java.util.LinkedHashSet<>();
                list.forEach(k -> {
                    if (k.asString("").matches("[a-z0-9-]{1,30}") && now.size() < KINDS) {
                        now.add(k.asString());
                    }
                });
                if (list.isArray()) {
                    if (now.contains(BOARD) && !hub.may(guest, "whiteboard.use")) {
                        now.remove(BOARD);
                    }
                    synchronized (Lines.this) {
                        look(); // perhaps they have just moved
                        kinds.keySet().retainAll(now);
                        told.keySet().retainAll(now);
                        again.addAll(now);
                        now.forEach(k -> kinds.computeIfAbsent(k, x -> serials.incrementAndGet()));
                        look();
                    }
                }
            } catch (RuntimeException e) {
                // something newer
            }
        }

        private double most() {
            return Math.max(500_000, rate * 125.0 * 3); // three seconds of it at once
        }

        private void part(ByteBuffer data, boolean lastOne) {
            if (guest == null || in.size() + data.remaining() > LONGEST) {
                in.reset();
                end();
                return;
            }
            byte[] some = new byte[data.remaining()];
            data.get(some);
            in.writeBytes(some);
            if (!lastOne) {
                return;
            }
            byte[] all = in.toByteArray();
            if (all.length > 1 << 20) {
                in = new ByteArrayOutputStream(); // does not keep the memory of a large one
            } else {
                in.reset();
            }
            passOn(all);
            slow(all.length);
        }

        /** Whoever sends more than allowed has to wait: nothing more is read from them until then. */
        private void slow(int bytes) {
            long now = System.nanoTime();
            free = Math.min(most(), free + (now - last) / 1e9 * rate * 125) - bytes;
            last = now;
            if (free < 0) {
                try {
                    Thread.sleep((long) Math.min(5000, -free / (rate * 125.0) * 1000));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        private void passOn(byte[] m) {
            int length = m.length < 4 ? 0 : m[0];
            if (length < 1 || m.length < length + 3) {
                return;
            }
            String kind = new String(m, 1, length, StandardCharsets.US_ASCII);
            ByteBuffer b = ByteBuffer.wrap(m, 1 + length, m.length - 1 - length);
            int count = b.getShort() & 0xffff;
            Told known = told.get(kind);
            if (known == null || b.remaining() < count * 4) {
                return;
            }
            List<Integer> to = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                to.add(b.getInt());
            }
            if (count == 0) {
                to.addAll(known.people.keySet());
            }
            byte[] rest = new byte[b.remaining()];
            b.get(rest);
            if (kind.equals(BOARD)) {
                board(known, rest);
            } else {
                relay(kind, known, to, rest);
            }
        }

        private byte[] frame(String kind, int from, byte[] data) {
            return ByteBuffer.allocate(1 + kind.length() + 4 + data.length).put((byte) kind.length()).put(kind.getBytes(StandardCharsets.US_ASCII)).putInt(from).put(data).array();
        }

        private void fromBoard(String message) {
            byte[] all = frame(BOARD, 0, message.getBytes(StandardCharsets.UTF_8));
            waiting.addAndGet(all.length);
            out.add(all);
        }

        /** Clients send everything about a board to the server alone; "?" asks for all that is on it, "Z" is the end of that. */
        private void board(Told known, byte[] data) {
            String text = new String(data, StandardCharsets.UTF_8);
            char what = text.isEmpty() ? ' ' : text.charAt(0);
            if (!hub.may(guest, "whiteboard.use")) {
                return;
            }
            try {
                if (what == '?') {
                    long early = asked + 2_000_000_000L - System.nanoTime();
                    if (asked != 0 && early > 0) {
                        Thread.sleep(early / 1_000_000 + 1);
                    }
                    asked = System.nanoTime();
                    hub.boards().all(known.channel).forEach(this::fromBoard);
                    fromBoard("Z");
                } else if (what == 'E' || what == 'F') {
                    Boards.Change c = hub.boards().change(known.channel, text);
                    if (c.back() != null) {
                        fromBoard(c.back());
                    }
                    if (c.news() != null) {
                        relay(BOARD, known, known.people.keySet(), c.news().getBytes(StandardCharsets.UTF_8));
                    }
                } else if (what == 'P' && data.length < 200) {
                    relay(BOARD, known, known.people.keySet(), data);
                }
            } catch (IOException e) {
                LOG.error("The whiteboard of channel {} cannot be read: {}", known.channel, e.toString());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private void relay(String kind, Told known, java.util.Collection<Integer> to, byte[] rest) {
            byte[] data = frame(kind, guest.id(), rest);
            int channel = guest.channel();
            long now = System.nanoTime();
            int sent = 0;
            for (int id : Set.copyOf(to)) {
                Line l = lines.get(id);
                Told theirs = l == null ? null : l.told.get(kind);
                if (l == null || l == this || l.guest.channel() != channel || theirs == null || theirs.channel != channel || !kinds.getOrDefault(kind, -1L).equals(theirs.people.get(guest.id()))) {
                    continue; // they do not know this person yet, or not any more
                }
                if (l.waiting.addAndGet(data.length) > WAITING) {
                    l.gone(); // it can come again
                    continue;
                }
                l.out.add(data);
                targets.put(id, now);
                sent++;
            }
            hub.sent((long) data.length * sent);
        }
    }
}
