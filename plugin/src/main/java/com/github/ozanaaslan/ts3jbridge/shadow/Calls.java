package com.github.ozanaaslan.ts3jbridge.shadow;

import com.github.ozanaaslan.ts3jbridge.api.log.Logger;
import com.github.ozanaaslan.ts3jbridge.direct.Line;
import com.github.ozanaaslan.ts3jbridge.direct.Person;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * One private call at a time. TeamSpeak only carries the ringing:
 * <pre>
 *   Nova → Ben:  call          Ben is asked
 *   Ben  → Nova: yes           and Ben's address, through the module Direct connections
 *   both:        (direct) sound, and small notes such as "muted"
 * </pre>
 * Every connection of a call has keys of its own that are forgotten afterwards, see {@link CallLine}.
 * Once they are connected, the server is not needed any more. Everything runs on one thread, except for the connection.
 */
final class Calls implements AutoCloseable {

    interface World {
        /** Through TeamSpeak. */
        void tell(Person to, String text);

        boolean blocks(Person who);

        void expect(String id, Person who, Consumer<Line> handler);

        void refuse(String id, Person who);

        void connect(String id, Person who, Consumer<Line> handler);

        /** Mutes the microphone in TeamSpeak before any sound of the call is taken; repeated every second. */
        void muteTeamSpeak();

        /** As it was before the call. */
        void restoreTeamSpeak();

        Voice voice(Voice.Way way);

        /** One of the others wrote something. */
        void said(Person who, String text);

        /** Something happened in the call. */
        void event(boolean bad, String text);

        /** The number for the circles of a new call, less than 0. */
        default long circles() {
            return -1;
        }

        /** The person with this uid, if they are on a server of the user now. */
        Optional<Person> find(String uid);

        /** Asks whether the user wants to be connected with somebody who is added by another one. */
        void meet(Person by, Person who, Consumer<Boolean> answer);
    }

    enum State { NONE, CALLING, RINGING, CONNECTING, TALKING, ENDED }

    /** @param text why it ended, otherwise empty */
    record View(State state, Person who, String text, long since, boolean muted, List<Other> others, Voice voice) {}

    /** @param number their sound has it in {@link Voice}
     *  @param check the same for both sides if nobody is in between */
    record Other(int number, Person who, boolean muted, String check) {}

    /** Somebody in the call, with a connection of their own. */
    private static final class Peer {
        final int number;
        final Person who;
        final CallLine line;
        final Ties.Out notes;
        volatile long heard = System.nanoTime();
        boolean muted;

        Peer(int number, Person who, CallLine line, Ties.Out notes) {
            this.number = number;
            this.who = who;
            this.line = line;
            this.notes = notes;
        }
    }

    /** Somebody who is asked to join the call, or a connection between two others or to one of them. */
    private record Pending(Person who, Person other, long until) {}

    /** Everybody's sound: to all, and from all in one queue. */
    private static final class Group implements Voice.Way {
        private static final Voice.Packet OVER = new Voice.Packet(0, new byte[0]);
        private final Map<Integer, Line> lines = new ConcurrentHashMap<>();
        private final LinkedBlockingQueue<Voice.Packet> all = new LinkedBlockingQueue<>(400);

        void add(int number, Line line) {
            lines.put(number, line);
            Thread t = new Thread(() -> {
                try {
                    while (true) {
                        all.offer(new Voice.Packet(number, line.receive()));
                    }
                } catch (IOException e) {
                    lines.remove(number);
                }
            }, "shadow-hear");
            t.setDaemon(true);
            t.setPriority(Thread.MAX_PRIORITY);
            t.start();
        }

        void end() {
            all.clear();
            all.offer(OVER);
        }

        @Override
        public void send(byte[] packet) {
            for (Line l : lines.values()) {
                try {
                    l.send(packet);
                } catch (IOException e) {
                    // it ends, as the reader notices too
                }
            }
        }

        @Override
        public Voice.Packet receive() throws IOException {
            try {
                Voice.Packet p = all.take();
                if (p == OVER) {
                    all.offer(OVER);
                    throw new IOException("closed");
                }
                return p;
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
        }
    }

    static final int VERSION = 3; // with keys for each call, and Opus
    static final int MOST = 8; // everybody sends to everybody
    private static final String CHAT = "chat|";
    static final int LONGEST = 4000; // signs of a message
    private static final long RING = TimeUnit.SECONDS.toNanos(40);
    private static final long CONNECT = TimeUnit.SECONDS.toNanos(25);
    private static final long QUIET = TimeUnit.SECONDS.toNanos(30);
    private static final long HELLO = 10; // seconds for the keys
    private static final long LOST = TimeUnit.SECONDS.toNanos(10);

    private final World world;
    private final Logger log;
    private final Consumer<View> change;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "shadow");
        t.setDaemon(true);
        return t;
    });
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Long> declined = new HashMap<>(); // who may not ring again until then

    private State state = State.NONE;
    private String id = "";
    private Person who;
    private long since;
    private long until;
    private String text = "";
    private boolean muted;
    private volatile int size = 1;
    private final Map<String, Peer> peers = new LinkedHashMap<>();     // in the call, by uid
    private final Map<String, Pending> invited = new HashMap<>();      // by the number of the invitation
    private final Map<String, Pending> introduced = new HashMap<>();   // two others that this side brings together
    private final Map<String, Pending> meeting = new HashMap<>();      // connections to people others have brought
    private int next = 1;
    private Group group;
    private Voice voice;
    private volatile Ties ties; // only while they talk
    private volatile View view = new View(State.NONE, null, "", 0, false, List.of(), null);

    Calls(World world, Logger log, Consumer<View> change) {
        this.world = world;
        this.log = log;
        this.change = change;
        worker.scheduleWithFixedDelay(() -> safely(this::look), 1, 1, TimeUnit.SECONDS);
    }

    View view() {
        return view;
    }

    /** The people in the call whose modules do this too. */
    Optional<com.github.ozanaaslan.ts3jbridge.direct.Circle> circle(String kind) {
        Ties t = ties;
        return t == null || view.state != State.TALKING ? Optional.empty() : Optional.of(t.circle(kind));
    }

    /** How many people are in the call that rings. */
    int size() {
        return size;
    }

    private void safely(Runnable what) {
        try {
            what.run();
        } catch (RuntimeException e) {
            log.error("Shadow", e);
        }
    }

    private void later(Runnable what) {
        try {
            worker.execute(() -> safely(what));
        } catch (RejectedExecutionException e) {
            // the module is off
        }
    }

    // ---- what the user does

    void call(Person to) {
        later(() -> {
            if (state == State.TALKING) {
                invite(to);
                return;
            }
            if (busy() || world.blocks(to)) {
                return;
            }
            begin(State.CALLING, number(), to, RING);
            String mine = id;
            world.expect(mine, to, l -> arrived(mine, to, l));
            world.tell(to, "call|" + mine + "|" + VERSION);
        });
    }

    private String number() {
        byte[] bytes = new byte[8];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /** Into the running call. */
    private void invite(Person to) {
        if (peers.containsKey(to.uid()) || invited.values().stream().anyMatch(p -> p.who.uid().equals(to.uid())) || world.blocks(to)) {
            return;
        }
        if (peers.size() + invited.size() + 1 >= MOST) {
            world.event(true, "A call without a server has room for " + MOST + " people.");
            return;
        }
        String mine = number();
        invited.put(mine, new Pending(to, null, System.nanoTime() + RING));
        world.expect(mine, to, l -> arrived(mine, to, l));
        world.tell(to, "call|" + mine + "|" + VERSION + "|" + (peers.size() + 1));
        world.event(false, "Calling \"" + CallView.name(to.name()) + "\"...");
    }

    void accept() {
        later(() -> {
            if (state == State.RINGING) {
                connect();
            }
        });
    }

    /** Declines, gives up or hangs up. */
    void end() {
        later(() -> {
            switch (state) {
                case RINGING -> {
                    declined.put(who.uid(), System.nanoTime() + QUIET);
                    world.tell(who, "no|" + id + "|declined");
                    stop(State.NONE, "");
                }
                case CALLING, CONNECTING, TALKING -> finish("You ended the call.");
                default -> stop(State.NONE, "");
            }
        });
    }

    void mute(boolean value) {
        later(() -> {
            if (state == State.TALKING) {
                muted = value;
                voice.mute(value);
                peers.values().forEach(p -> p.notes.add(value ? "muted" : "open"));
                show();
            }
        });
    }

    /** Writes to the other person, over the connection of the call. */
    void say(String text) {
        String cut = text.length() > LONGEST ? text.substring(0, text.offsetByCodePoints(0, text.codePointCount(0, LONGEST))) : text;
        later(() -> {
            if (state == State.TALKING) {
                peers.values().forEach(p -> p.notes.add(CHAT + cut));
            }
        });
    }

    // ---- what arrives through TeamSpeak

    void received(Person from, String message) {
        String[] p = message.split("\\|", 4);
        if (p.length < 2 || !p[1].matches("[a-f0-9]{16}")) {
            return;
        }
        later(() -> {
            if (p[0].equals("call")) {
                ringing(from, p[1], p.length > 3 && p[3].matches("[2-9]") ? Integer.parseInt(p[3]) : 1);
                return;
            }
            Pending guest = invited.get(p[1]);
            if (guest != null && guest.who.uid().equals(from.uid())) {
                String name = "\"" + CallView.name(from.name()) + "\"";
                if (p[0].equals("yes")) {
                    invited.put(p[1], new Pending(guest.who, null, System.nanoTime() + CONNECT));
                } else if (p[0].equals("no") || p[0].equals("end")) {
                    invited.remove(p[1]);
                    world.refuse(p[1], from);
                    world.event(true, name + (p.length > 2 && p[2].equals("busy") ? " is busy in another call." : " declined."));
                }
                return;
            }
            if (!busy() || !p[1].equals(id) || !from.uid().equals(who.uid())) {
                return;
            }
            switch (p[0]) {
                case "yes" -> {
                    if (state == State.CALLING) {
                        begin(State.CONNECTING, id, who, CONNECT);
                    }
                }
                case "no" -> {
                    if (state == State.CALLING) {
                        stop(State.ENDED, p.length > 2 && p[2].equals("busy") ? "Busy in another call." : "Declined.");
                    }
                }
                case "end" -> {
                    if (state == State.RINGING) {
                        stop(State.ENDED, "You missed the call.");
                    } else if (state != State.TALKING) { // there the connection itself says it
                        stop(State.ENDED, "The call was ended.");
                    }
                }
                default -> { }
            }
        });
    }

    private void ringing(Person from, String theirs, int people) {
        if (world.blocks(from) || busy() && theirs.equals(id)) {
            return;
        }
        if (state == State.CALLING && from.uid().equals(who.uid())) { // both at once: the smaller number counts
            if (theirs.compareTo(id) < 0) {
                world.refuse(id, who);
                id = theirs;
                connect();
            }
            return;
        }
        if (busy()) {
            world.tell(from, "no|" + theirs + "|busy");
            return;
        }
        Long rest = declined.get(from.uid());
        if (rest != null && rest - System.nanoTime() > 0) {
            world.tell(from, "no|" + theirs + "|declined");
            return;
        }
        text = "";
        size = people;
        begin(State.RINGING, theirs, from, RING);
    }

    private void connect() {
        begin(State.CONNECTING, id, who, CONNECT);
        world.tell(who, "yes|" + id);
        String mine = id;
        Person to = who;
        world.connect(mine, to, l -> arrived(mine, to, l));
    }

    // ---- the connection

    /** On a thread of the connection, which this uses for reading. */
    private void arrived(String forCall, Person from, Line raw) {
        CallLine l;
        java.util.concurrent.Future<?> late = null;
        try {
            late = worker.schedule(raw::close, HELLO, TimeUnit.SECONDS);
            l = CallLine.begin(raw, forCall);
            if (!late.cancel(false)) {
                return; // closed already
            }
        } catch (IOException | RejectedExecutionException e) {
            log.debug("No keys for a call: {}", e.toString());
            if (late != null) {
                late.cancel(false);
            }
            raw.close();
            later(() -> {
                if ((state == State.CALLING || state == State.CONNECTING) && forCall.equals(id)) {
                    finish("The call could not be encrypted. The other person needs the same version of Shadow.");
                }
            });
            return;
        }
        Ties.Out out = new Ties.Out();
        Peer[] mine = new Peer[1];
        java.util.concurrent.CountDownLatch known = new java.util.concurrent.CountDownLatch(1);
        later(() -> {
            boolean first = (state == State.CALLING || state == State.CONNECTING) && forCall.equals(id);
            boolean later = state == State.TALKING && !peers.containsKey(from.uid()) && (invited.containsKey(forCall) || meeting.containsKey(forCall));
            if (!first && !later) {
                known.countDown();
                l.close();
                return;
            }
            world.refuse(forCall, from); // nobody else with this number
            Peer p = mine[0] = new Peer(next++, from, l, out);
            if (first) {
                muted = false;
                group = new Group();
                ties = new Ties(world.circles());
                world.muteTeamSpeak(); // first: nothing said here may reach the server
                voice = world.voice(group);
                log.info("The call has begun");
            }
            peers.put(from.uid(), p);
            group.add(p.number, l);
            ties.joined(p.number, from, out);
            known.countDown();
            if (muted) {
                out.add("muted");
            }
            if (first) {
                begin(State.TALKING, id, who, 0);
                return;
            }
            meeting.remove(forCall);
            show();
            world.event(false, "\"" + CallView.name(from.name()) + "\" joined the call");
            if (invited.remove(forCall) != null) {
                for (Peer other : peers.values()) {
                    if (other != p) { // first the one who is here already is asked
                        String link = number();
                        introduced.put(link, new Pending(other.who, from, System.nanoTime() + 2 * RING));
                        other.notes.add("meet|" + link + "|" + from.uid());
                    }
                }
            }
        });
        Thread writer = new Thread(() -> {
            try {
                while (true) {
                    Object note = out.take(2000);
                    if (note instanceof byte[] data) {
                        l.write(data);
                        out.written(data);
                        continue;
                    }
                    l.write((note == null ? "here" : (String) note).getBytes(StandardCharsets.UTF_8));
                    if ("bye".equals(note)) {
                        Thread.sleep(300); // closing loses what is still on its way
                        l.close();
                        return;
                    }
                }
            } catch (IOException | InterruptedException e) {
                // the reader notices it too
            }
        }, "shadow-notes");
        writer.setDaemon(true);
        writer.start();
        try {
            while (true) {
                byte[] note = l.read();
                if (mine[0] != null) {
                    mine[0].heard = System.nanoTime();
                }
                if (Ties.covers(note)) {
                    Ties t = known.await(5, TimeUnit.SECONDS) ? ties : null; // the other side may be faster than the worker here
                    if (t != null && mine[0] != null) {
                        t.got(mine[0].number, note);
                    }
                    continue;
                }
                if (note.length > 4 * LONGEST + CHAT.length()) {
                    continue;
                }
                String word = new String(note, StandardCharsets.UTF_8);
                later(() -> {
                    if (mine[0] != null && peers.get(from.uid()) == mine[0]) {
                        note(mine[0], word);
                    }
                });
            }
        } catch (IOException | InterruptedException e) {
            later(() -> {
                if (mine[0] != null && peers.get(from.uid()) == mine[0]) {
                    gone(mine[0], "The connection was lost.");
                }
            });
        } finally {
            writer.interrupt();
        }
    }

    /** From somebody in the call. */
    private void note(Peer p, String word) {
        if (word.startsWith(CHAT)) {
            String said = word.substring(CHAT.length()).replaceAll("[\\p{Cntrl}&&[^\n\t]]", "").strip();
            if (!said.isEmpty()) {
                world.said(p.who, said);
            }
            return;
        }
        String[] part = word.split("\\|", 3);
        boolean link = part.length == 3 && part[1].matches("[a-f0-9]{16}");
        switch (part[0]) {
            case "muted", "open" -> {
                p.muted = word.equals("muted");
                show();
            }
            case "bye" -> gone(p, "The call was ended.");
            case "meet" -> {
                if (link) {
                    meet(p, part[1], part[2]);
                }
            }
            case "ready" -> { // the first of the two is waiting for the second
                Pending two = introduced.get(part.length > 1 ? part[1] : "");
                Peer second = two == null || !two.who.uid().equals(p.who.uid()) ? null : peers.get(two.other.uid());
                if (second != null) {
                    introduced.remove(part[1]);
                    second.notes.add("go|" + part[1] + "|" + p.who.uid());
                }
            }
            case "go" -> {
                Person to = link ? world.find(part[2]).orElse(null) : null;
                if (to == null || world.blocks(to) || peers.containsKey(to.uid())) {
                    p.notes.add("lost|" + (link ? part[1] : "") + "|");
                } else {
                    meeting.put(part[1], new Pending(to, null, System.nanoTime() + CONNECT));
                    world.connect(part[1], to, l -> arrived(part[1], to, l));
                }
            }
            case "lost" -> world.event(true, "\"" + CallView.name(p.who.name()) + "\" does not hear everybody: some people here are not on a common TeamSpeak server.");
            default -> { } // "here", or something newer
        }
    }

    /** Somebody here has added another one. */
    private void meet(Peer by, String link, String uid) {
        Person to = world.find(uid).orElse(null);
        if (to == null || world.blocks(to) || peers.size() + 1 >= MOST) {
            by.notes.add("lost|" + link + "|");
            return;
        }
        if (peers.containsKey(uid)) {
            return;
        }
        world.meet(by.who, to, yes -> later(() -> {
            if (state != State.TALKING || peers.get(by.who.uid()) != by) {
                return;
            }
            if (!yes) {
                end();
                return;
            }
            meeting.put(link, new Pending(to, null, System.nanoTime() + CONNECT));
            world.expect(link, to, l -> arrived(link, to, l));
            by.notes.add("ready|" + link);
        }));
    }

    /** One of them is not in the call any more. Without anybody else it is over. */
    private void gone(Peer p, String why) {
        if (peers.size() == 1) {
            stop(State.ENDED, why);
            return;
        }
        peers.remove(p.who.uid());
        p.line.close();
        ties.left(p.number);
        if (voice != null) {
            voice.forget(p.number);
        }
        if (p.who.uid().equals(who.uid())) {
            who = peers.values().iterator().next().who;
        }
        show();
        world.event(false, "\"" + CallView.name(p.who.name()) + "\" left the call");
    }

    private boolean busy() {
        return state != State.NONE && state != State.ENDED;
    }

    private void begin(State next, String number, Person person, long time) {
        state = next;
        id = number;
        who = person;
        text = "";
        since = System.nanoTime();
        until = time == 0 ? 0 : since + time;
        show();
    }

    private void show() {
        view = new View(state, who, text, since, muted, peers.values().stream().map(p -> new Other(p.number, p.who, p.muted, p.line.number())).toList(), voice);
        change.accept(view);
    }

    /** Ends it here and tells the other side. */
    private void finish(String why) {
        if (state == State.TALKING) {
            for (Peer p : peers.values()) {
                p.notes.add("bye"); // the writer closes it afterwards
                worker.schedule(p.line::close, 2, TimeUnit.SECONDS);
            }
            peers.clear();
        } else {
            world.tell(who, "end|" + id);
        }
        stop(State.ENDED, why);
    }

    private void stop(State next, String why) {
        boolean talked = state == State.TALKING;
        if (who != null) {
            world.refuse(id, who);
        }
        if (voice != null) {
            voice.close();
            voice = null;
        }
        if (group != null) {
            group.end();
            group = null;
        }
        if (ties != null) {
            ties.close();
            ties = null;
        }
        peers.values().forEach(p -> p.line.close());
        peers.clear();
        invited.forEach((number, p) -> {
            world.refuse(number, p.who);
            world.tell(p.who, "end|" + number);
        });
        meeting.forEach((number, p) -> world.refuse(number, p.who));
        invited.clear();
        meeting.clear();
        introduced.clear();
        state = next;
        text = why;
        until = 0;
        muted = false;
        if (talked) {
            log.info("The call has ended");
            world.restoreTeamSpeak();
        }
        show();
    }

    private void look() {
        long now = System.nanoTime();
        declined.values().removeIf(t -> t - now < 0);
        if (state == State.TALKING) {
            for (Peer p : List.copyOf(peers.values())) {
                if (state == State.TALKING && now - p.heard > LOST) {
                    gone(p, "The connection was lost.");
                }
            }
            if (state == State.TALKING) {
                world.muteTeamSpeak();
                over(invited, now, (number, p) -> {
                    world.tell(p.who, "end|" + number);
                    world.event(true, "No answer from \"" + CallView.name(p.who.name()) + "\"");
                });
                over(meeting, now, (number, p) -> world.event(true, "Your computer could not reach \"" + CallView.name(p.who.name()) + "\". You do not hear each other."));
                introduced.values().removeIf(p -> p.until - now < 0);
            }
        } else if (until != 0 && until - now < 0) {
            switch (state) {
                case CALLING -> finish("No answer. The other person needs the module Shadow too.");
                case RINGING -> stop(State.ENDED, "You missed the call.");
                case CONNECTING -> finish("Your computers could not reach each other.");
                default -> { }
            }
        }
    }

    private void over(Map<String, Pending> all, long now, BiConsumer<String, Pending> then) {
        for (Map.Entry<String, Pending> e : List.copyOf(all.entrySet())) {
            if (e.getValue().until - now < 0) {
                all.remove(e.getKey());
                world.refuse(e.getKey(), e.getValue().who);
                then.accept(e.getKey(), e.getValue());
            }
        }
    }

    @Override
    public void close() {
        try {
            worker.submit(() -> safely(() -> {
                if (state == State.RINGING) {
                    world.tell(who, "no|" + id + "|declined");
                    stop(State.NONE, "");
                } else if (busy()) {
                    finish("");
                }
            })).get(3, TimeUnit.SECONDS);
            Thread.sleep(state == State.ENDED ? 350 : 0); // for the "bye"
        } catch (Exception e) {
            log.debug("The call did not end in time: {}", e.toString());
        }
        worker.shutdownNow();
    }
}
