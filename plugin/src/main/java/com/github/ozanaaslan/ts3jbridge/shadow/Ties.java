package com.github.ozanaaslan.ts3jbridge.shadow;

import com.github.ozanaaslan.ts3jbridge.direct.Circle;
import com.github.ozanaaslan.ts3jbridge.direct.Person;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * What modules send each other in a call: the same circles as those of a channel, over the connections that the call has
 * anyway. So a video needs no server and no new question, and goes on when TeamSpeak loses its server. Between the notes
 * of the call:
 * <pre>
 *   0 j kind        I take part in this      0 l kind        not any more
 *   0 d kind data   for this
 * </pre>
 * Earlier versions leave out notes that begin with 0.
 */
final class Ties implements AutoCloseable {

    private static final long MOST = 64L << 20; // bytes that wait for one person

    /** What waits to be written to one person: short notes first, they must not wait for a video. */
    static final class Out {
        private final ArrayDeque<String> notes = new ArrayDeque<>();
        private final ArrayDeque<byte[]> data = new ArrayDeque<>();
        private long bytes;

        synchronized void add(String note) {
            notes.add(note);
            notifyAll();
        }

        synchronized boolean data(byte[] more) {
            if (bytes + more.length > MOST) {
                return false;
            }
            bytes += more.length;
            data.add(more);
            notifyAll();
            return true;
        }

        /** With what is being written now. */
        synchronized long waiting() {
            return bytes;
        }

        /** @return a String or bytes; null if there was nothing for so long */
        synchronized Object take(long milliseconds) throws InterruptedException {
            if (notes.isEmpty() && data.isEmpty()) {
                wait(milliseconds);
            }
            return notes.isEmpty() ? data.poll() : notes.poll();
        }

        synchronized void written(byte[] some) {
            bytes -= some.length;
        }
    }

    private static final class Peer {
        final Person who;
        final Out out;
        final Set<String> kinds = new HashSet<>(); // that they take part in

        Peer(Person who, Out out) {
            this.who = who;
            this.out = out;
        }
    }

    private final long number;
    private final Map<Integer, Peer> peers = new LinkedHashMap<>(); // these two with the lock
    private final Map<String, Ring> rings = new HashMap<>();
    private final Map<Person, Out> outs = new ConcurrentHashMap<>();
    private boolean closed;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "shadow-ties");
        t.setDaemon(true);
        return t;
    });

    /** @param number instead of that of a server; less than 0 */
    Ties(long number) {
        this.number = number;
    }

    /** The same on every computer in the call, wherever they know each other from. */
    static int id(String clientUid) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(clientUid.getBytes(StandardCharsets.UTF_8));
            return 1 + (ByteBuffer.wrap(d).getInt() >>> 1) % 999_999_998;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static boolean covers(byte[] note) {
        return note.length > 0 && note[0] == 0;
    }

    private static byte[] note(char what, String kind, byte[] data) {
        byte[] k = kind.getBytes(StandardCharsets.US_ASCII);
        return ByteBuffer.allocate(3 + k.length + data.length).put((byte) 0).put((byte) what).put((byte) k.length).put(k).put(data).array();
    }

    private void later(Runnable what) {
        try {
            worker.execute(what);
        } catch (RejectedExecutionException e) {
            // it is over
        }
    }

    // ---- the call

    synchronized void joined(int peer, Person who, Out out) {
        if (closed) {
            return;
        }
        Peer p = new Peer(new Person(number, id(who.clientUid()), who.clientUid(), CallView.name(who.name())), out);
        peers.put(peer, p);
        outs.put(p.who, out);
        rings.values().stream().filter(Ring::begun).forEach(r -> out.data(note('j', r.kind, new byte[0])));
    }

    synchronized void left(int peer) {
        Peer p = peers.remove(peer);
        if (p != null) {
            outs.remove(p.who);
            rings.values().forEach(Ring::look);
        }
    }

    /** On the thread that reads from this person: the next one is read when this one is done. */
    void got(int peer, byte[] m) {
        int length = m.length < 3 ? 0 : m[2];
        if (length < 1 || m.length < 3 + length) {
            return;
        }
        String kind = new String(m, 3, length, StandardCharsets.US_ASCII);
        Ring r;
        Person who;
        synchronized (this) {
            Peer p = peers.get(peer);
            if (p == null) {
                return;
            }
            who = p.who;
            r = rings.get(kind);
            if (m[1] == 'j' && p.kinds.size() < 100 ? p.kinds.add(kind) : m[1] == 'l' && p.kinds.remove(kind)) {
                if (r != null) {
                    r.look();
                }
            }
        }
        if (m[1] == 'd' && r != null) {
            try {
                worker.submit(() -> r.got(who, Arrays.copyOfRange(m, 3 + length, m.length))).get();
            } catch (RejectedExecutionException | ExecutionException e) {
                // it is over, or the module could not use it
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    synchronized Circle circle(String kind) {
        return rings.computeIfAbsent(kind, Ring::new);
    }

    @Override
    public synchronized void close() {
        closed = true;
        peers.clear();
        outs.clear();
        List.copyOf(rings.values()).forEach(Ring::end);
        worker.shutdown();
    }

    private final class Ring implements Circle {
        private final String kind;
        private volatile List<Person> people = List.of(); // changed on the worker
        private volatile BiConsumer<Person, byte[]> data;
        private volatile Consumer<Person> join;
        private volatile Runnable change = () -> { };
        private volatile boolean offering;
        private volatile boolean over;

        Ring(String kind) {
            this.kind = kind;
        }

        private boolean begun() {
            return data != null && join != null;
        }

        /** With the lock: whoever has both begun hears of each other. */
        private void look() {
            List<Person> now = over || !begun() ? List.of() : peers.values().stream().filter(p -> p.kinds.contains(kind)).map(p -> p.who).toList();
            later(() -> {
                List<Person> before = people;
                if (now.equals(before)) {
                    return;
                }
                people = now;
                List<Person> fresh = new ArrayList<>(now);
                fresh.removeAll(before);
                fresh.forEach(join);
                change.run();
            });
        }

        private void begin() {
            synchronized (Ties.this) {
                if (begun() && !over) {
                    peers.values().forEach(p -> p.out.data(note('j', kind, new byte[0])));
                    look();
                }
            }
        }

        private void got(Person who, byte[] what) {
            if (people.contains(who) && !over) {
                data.accept(who, what);
            }
        }

        /** With the lock. */
        private void end() {
            if (!over) {
                over = true;
                offering = false;
                rings.remove(kind, this);
                peers.values().forEach(p -> p.out.data(note('l', kind, new byte[0])));
                look();
            }
        }

        @Override
        public long server() {
            return number;
        }

        @Override
        public long channel() {
            return 0;
        }

        /** Nobody has to be asked: they are connected already. */
        @Override
        public void offer() {
            offering = !over;
            later(() -> change.run());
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
            later(() -> change.run());
        }

        @Override
        public long waiting(Person to) {
            Out o = outs.get(to);
            return o == null ? 0 : o.waiting();
        }

        @Override
        public void ask() { }

        @Override
        public List<Person> people() {
            return people;
        }

        @Override
        public void send(byte[] message) {
            send(people, message);
        }

        @Override
        public void send(Person to, byte[] message) {
            send(List.of(to), message);
        }

        @Override
        public void send(java.util.Collection<Person> to, byte[] message) {
            if (over || message.length > MAX_BYTES - 1000) {
                return;
            }
            byte[] all = note('d', kind, message);
            for (Person p : to) {
                Out o = outs.get(p);
                if (o != null) {
                    o.data(all);
                }
            }
        }

        @Override
        public Circle onData(BiConsumer<Person, byte[]> handler) {
            boolean before = begun();
            data = handler;
            if (!before) {
                begin();
            }
            return this;
        }

        @Override
        public Circle onJoin(Consumer<Person> handler) {
            boolean before = begun();
            join = handler;
            if (!before) {
                begin();
            }
            return this;
        }

        @Override
        public Circle onChange(Runnable handler) {
            change = handler;
            return this;
        }

        @Override
        public void close() {
            synchronized (Ties.this) {
                end();
            }
        }
    }
}
