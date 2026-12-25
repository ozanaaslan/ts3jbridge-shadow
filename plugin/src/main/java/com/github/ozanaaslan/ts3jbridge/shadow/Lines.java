package com.github.ozanaaslan.ts3jbridge.shadow;

import com.github.ozanaaslan.ts3jbridge.direct.Circle;
import com.github.ozanaaslan.ts3jbridge.direct.Person;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * What modules send each other on a server: the same circles as those of Direct connections, but the server passes everything
 * on, so nobody sees an IP address and the user uploads only once. About the messages see the class of the same name in the
 * server. It has a connection of its own beside {@link Remote}, only while a module needs it.
 */
final class Lines implements AutoCloseable {

    /** What the room does for it. */
    interface World {
        /** Asks the server for a word; it comes to {@link #open}. */
        void word();

        boolean blocks(String member, String teamSpeak);

        /** How this channel is encrypted now. */
        ChannelKey.Veil.Now key(int channel);
    }

    private static final Object END = new Object();
    private static final int LONGEST = 8 << 20;
    private static final long MOST = 64 << 20; // waiting here

    private final World world;
    private final Address address;
    private final String known;
    private final long number;
    private final Map<String, Ring> rings = new ConcurrentHashMap<>();
    private final Map<Integer, Long> late = new ConcurrentHashMap<>(); // bytes that wait on the server
    private final LinkedBlockingQueue<Object> out = new LinkedBlockingQueue<>();
    private final AtomicLong bytes = new AtomicLong(); // that wait here
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "shadow-line");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean closed;
    private volatile boolean ready;
    private boolean asked; // only on the worker, as all that follows
    private String said = "";
    private Thread writer;

    /** @param number of the room, instead of that of a TeamSpeak server; less than 0 */
    Lines(World world, Address address, String known, long number) {
        this.world = world;
        this.address = address;
        this.known = known;
        this.number = number;
    }

    private void later(Runnable what) {
        try {
            worker.execute(what);
        } catch (RejectedExecutionException e) {
            // it is over
        }
    }

    /** @param channel the one the user is in now */
    synchronized Circle ring(String kind, int channel) {
        Ring r = rings.get(kind);
        if (r != null && r.channel == channel) {
            return r;
        }
        if (r != null) {
            r.end();
        }
        Ring fresh = new Ring(kind, channel);
        rings.put(kind, fresh);
        return fresh;
    }

    /** The user is in another channel: everything there is over. */
    synchronized void moved() {
        List.copyOf(rings.values()).forEach(Ring::end);
    }

    /** Somebody is blocked now, or not any more. */
    void check() {
        later(() -> rings.values().forEach(r -> r.people(r.told)));
    }

    // ---- the connection

    /** On the worker, whenever something has changed. */
    private void look() {
        if (closed) {
            return;
        }
        String now = Json.write("in", rings.values().stream().filter(Ring::begun).map(r -> r.kind).sorted().toList());
        boolean fresh = rings.values().stream().anyMatch(r -> r.begun() && !r.said);
        if (ready && (fresh || !now.equals(said))) {
            said = now;
            rings.values().forEach(r -> r.said |= r.begun());
            out.add(now); // also if it is the same: a new circle has to hear who is there
        } else if (!ready && !asked && rings.values().stream().anyMatch(Ring::begun)) {
            asked = true;
            world.word();
            worker.schedule(() -> { // no answer, or no connection
                if (!ready) {
                    asked = false;
                    look();
                }
            }, 15, TimeUnit.SECONDS);
        }
    }

    void open(String word) {
        later(() -> {
            if (asked && !closed && writer == null) {
                writer = new Thread(() -> run(word), "shadow-line-write");
                writer.setDaemon(true);
                writer.start();
            }
        });
    }

    private void run(String word) {
        try (HttpClient client = HttpClient.newBuilder().sslContext(Trust.context(known, seen -> { })).connectTimeout(Duration.ofSeconds(10)).build()) {
            try {
                WebSocket ws = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(10)).buildAsync(URI.create(Tunnels.way(address).uri() + "/line"), new Listener()).get(15, TimeUnit.SECONDS);
                ws.sendText(word, true).get(10, TimeUnit.SECONDS);
                while (true) {
                    Object next = out.poll(10, TimeUnit.SECONDS);
                    if (next == END) {
                        ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(2, TimeUnit.SECONDS);
                        break;
                    }
                    if (next instanceof byte[] data) {
                        ws.sendBinary(ByteBuffer.wrap(data), true).get(30, TimeUnit.SECONDS);
                        bytes.addAndGet(-data.length);
                    } else {
                        ws.sendText(next == null ? "{}" : (String) next, true).get(30, TimeUnit.SECONDS);
                    }
                }
                ws.abort();
            } catch (ExecutionException | TimeoutException | java.io.IOException e) {
                // it is gone
            }
            client.shutdownNow();
        } catch (InterruptedException | GeneralSecurityException | RuntimeException e) {
            // the same
        }
        later(() -> {
            ready = false;
            writer = null;
            said = "";
            rings.values().forEach(r -> r.said = r.greeted = false);
            out.clear();
            bytes.set(0);
            late.clear();
            rings.values().forEach(r -> r.people(Map.of()));
            if (!closed) {
                worker.schedule(() -> {
                    asked = false;
                    look();
                }, 2, TimeUnit.SECONDS);
            }
        });
    }

    /** What arrives goes to the worker piece by piece, and the next one is only read when the last one is done. */
    private final class Listener implements WebSocket.Listener {
        private final StringBuilder text = new StringBuilder();
        private final ByteArrayOutputStream data = new ByteArrayOutputStream();

        private void then(WebSocket ws, Runnable what) {
            later(() -> {
                try {
                    what.run();
                } finally {
                    ws.request(1);
                }
            });
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence some, boolean last) {
            text.append(some);
            if (last && text.length() < 1_000_000) {
                String all = text.toString();
                text.setLength(0);
                then(ws, () -> {
                    try {
                        told(Json.read(all));
                    } catch (IllegalArgumentException e) {
                        // not understood
                    }
                });
            } else {
                ws.request(1);
            }
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer some, boolean last) {
            byte[] part = new byte[some.remaining()];
            some.get(part);
            if (data.size() + part.length > LONGEST) {
                ws.abort();
                out.add(END);
                return null;
            }
            data.writeBytes(part);
            if (last) {
                byte[] all = data.toByteArray();
                data.reset();
                then(ws, () -> got(all));
            } else {
                ws.request(1);
            }
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            out.add(END);
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            out.add(END);
        }
    }

    private void told(Map<String, Object> m) {
        switch (Json.text(m, "t")) {
            case "ready" -> {
                ready = true;
                look();
            }
            case "people" -> {
                Ring r = rings.get(Json.text(m, "kind"));
                if (r != null && r.channel == Json.number(m, "channel")) {
                    Map<Person, Known> all = new LinkedHashMap<>();
                    for (Map<String, Object> p : Json.maps(m, "people")) {
                        Person who = new Person(number, Json.number(p, "id"), Json.text(p, "member"), CallView.name(Json.text(p, "name")));
                        all.put(who, new Known(Json.big(p, "serial"), Json.text(p, "teamSpeak")));
                    }
                    r.people(all);
                    if (m.get("server") == Boolean.TRUE && !r.greeted) {
                        r.greeted = true;
                        r.join.accept(new Person(number, 0, "", ""));
                    }
                }
            }
            case "waiting" -> {
                Map<Integer, Long> now = new LinkedHashMap<>();
                Json.map(m, "to").forEach((id, n) -> {
                    if (id.matches("\\d{1,9}") && n instanceof Double d) {
                        now.put(Integer.parseInt(id), d.longValue());
                    }
                });
                late.keySet().retainAll(now.keySet());
                late.putAll(now);
            }
            default -> { }
        }
    }

    private void got(byte[] m) {
        int length = m.length < 6 ? 0 : m[0];
        if (length < 1 || m.length < 5 + length) {
            return;
        }
        Ring r = rings.get(new String(m, 1, length, StandardCharsets.US_ASCII));
        int from = ByteBuffer.wrap(m).getInt(1 + length);
        if (r != null && from == 0) {
            r.data.accept(new Person(number, 0, "", ""), java.util.Arrays.copyOfRange(m, 5 + length, m.length));
        } else if (r != null) {
            for (Person p : r.people) {
                if (p.id() == from) {
                    byte[] data = java.util.Arrays.copyOfRange(m, 5 + length, m.length);
                    ChannelKey.Veil.Now k = world.key(r.channel);
                    if (k.secret() && k.key() == null) {
                        return;
                    }
                    try {
                        data = k.secret() ? k.key().open("line|" + r.kind, p.uid(), data) : data;
                    } catch (GeneralSecurityException e) {
                        return; // with another password, or not from this person
                    }
                    r.data.accept(p, data);
                    return;
                }
            }
        }
    }

    @Override
    public void close() {
        moved();
        closed = true;
        out.add(END);
        later(worker::shutdown);
    }

    /** @param serial another one if they have been away in the meantime */
    private record Known(long serial, String teamSpeak) {}

    private final class Ring implements Circle {
        private final String kind;
        private final int channel;
        private final byte[] head;
        private volatile List<Person> people = List.of();
        private volatile BiConsumer<Person, byte[]> data;
        private volatile Consumer<Person> join;
        private volatile Runnable change = () -> { };
        private volatile boolean offering;
        private volatile boolean over;
        private Map<Person, Known> told = Map.of();
        private boolean said; // the server knows about this one
        private boolean greeted; // by the server, if it takes part itself
        private final Map<Person, Long> there = new LinkedHashMap<>();

        Ring(String kind, int channel) {
            this.kind = kind;
            this.channel = channel;
            head = kind.getBytes(StandardCharsets.US_ASCII);
        }

        private boolean begun() {
            return data != null && join != null;
        }

        /** On the worker. */
        private void people(Map<Person, Known> all) {
            told = all;
            Map<Person, Known> now = new LinkedHashMap<>(all);
            now.entrySet().removeIf(e -> world.blocks(e.getKey().uid(), e.getValue().teamSpeak));
            if (there.entrySet().removeIf(e -> !now.containsKey(e.getKey()) || now.get(e.getKey()).serial != e.getValue())) {
                people = List.copyOf(there.keySet());
                change.run();
            }
            List<Person> fresh = new ArrayList<>();
            now.forEach((p, k) -> {
                if (there.put(p, k.serial) == null) {
                    fresh.add(p);
                }
            });
            if (!fresh.isEmpty()) {
                people = List.copyOf(there.keySet());
                fresh.forEach(join);
                change.run();
            }
        }

        /** The channel or the server was left. */
        private void end() {
            if (!over) {
                over = true;
                offering = false;
                rings.remove(kind, this);
                later(() -> {
                    there.clear();
                    people = List.of();
                    change.run();
                    look();
                });
            }
        }

        @Override
        public long server() {
            return number;
        }

        @Override
        public long channel() {
            return channel;
        }

        /** Nobody has to be asked: the server passes it on, so no address is shown. */
        @Override
        public void offer() {
            offering = !over;
            later(change);
        }

        @Override
        public Circle hideFrom(Predicate<Person> hidden) {
            return this; // whoever offers something says it to each person
        }

        @Override
        public boolean isOffering() {
            return offering;
        }

        @Override
        public void withdraw() {
            offering = false;
            later(change);
        }

        @Override
        public long waiting(Person to) {
            return bytes.get() + late.getOrDefault(to.id(), 0L);
        }

        @Override
        public void ask() { }

        @Override
        public List<Person> people() {
            return people;
        }

        @Override
        public boolean once() {
            return true;
        }

        @Override
        public void send(byte[] message) {
            pass(List.of(), message);
        }

        @Override
        public void send(Person to, byte[] message) {
            pass(List.of(to), message);
        }

        @Override
        public void send(Collection<Person> to, byte[] message) {
            if (!to.isEmpty()) {
                pass(to, message);
            }
        }

        private void pass(Collection<Person> to, byte[] plain) {
            ChannelKey.Veil.Now k = world.key(channel);
            if (k.secret() && k.key() == null) {
                return;
            }
            byte[] message;
            try {
                message = k.secret() ? k.key().seal("line|" + kind, k.me(), plain) : plain;
            } catch (GeneralSecurityException e) {
                return;
            }
            if (over || !ready || bytes.get() > MOST || message.length > LONGEST - 10_000) {
                return;
            }
            ByteBuffer b = ByteBuffer.allocate(3 + head.length + 4 * to.size() + message.length).put((byte) head.length).put(head).putShort((short) to.size());
            to.forEach(p -> b.putInt(p.id()));
            byte[] all = b.put(message).array();
            bytes.addAndGet(all.length);
            out.add(all);
        }

        @Override
        public Circle onData(BiConsumer<Person, byte[]> handler) {
            data = handler;
            later(Lines.this::look);
            return this;
        }

        @Override
        public Circle onJoin(Consumer<Person> handler) {
            join = handler;
            later(Lines.this::look);
            return this;
        }

        @Override
        public Circle onChange(Runnable handler) {
            change = handler;
            return this;
        }

        @Override
        public void close() {
            if (!over) {
                over = true;
                offering = false;
                people = List.of();
                rings.remove(kind, this);
                later(Lines.this::look);
            }
        }
    }
}
