package com.github.ozanaaslan.ts3jbridge.shadow.server;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The server itself: who is here, in which channel, and what they may do. Messages are JSON with the kind in "t". After
 * each change everybody gets the whole picture ("state"). All of it under one lock; only sound goes past it.
 */
final class Hub {

    static final int VERSION = 2; // with Opus and channels that encrypt
    private static final Logger LOG = LoggerFactory.getLogger("shadow");
    private static final int NEW = 20; // people from one address who were never here before, in an hour
    private static final long LOGIN = TimeUnit.SECONDS.toNanos(20);
    private static final int CHANNELS = 500;
    private static final int TEXT = 4000;
    private static final int SEALED = 24_000; // 4000 characters, encrypted
    private static final List<List<String>> KNOWN = Permissions.KNOWN.entrySet().stream().map(e -> List.of(e.getKey(), e.getValue())).toList();

    /** How a client is reached. */
    interface Wire {
        void text(String message);

        void sound(byte[] packet);

        /** Measures how long it takes; the answer goes to {@link Hub#ping}. */
        void ping();

        /** After what is still waiting. */
        void close();
    }

    /** Somebody connected, first without a name. */
    static final class Guest {
        private final Wire wire;
        private final String host;
        private final String ip;
        private final long since = System.nanoTime();
        private int id;
        private String challenge = "";
        private byte[] key;
        private String member = "";
        private String name = "";
        private String teamSpeak = "";
        private long connected;
        private boolean muted;
        private boolean deaf;
        private volatile boolean gone;
        private String away;    // null: here
        private boolean talk;   // may speak in this channel, though it is moderated
        private boolean asks;   // would like to
        private String client = "";
        private String platform = "";
        private long slowed; // when they were told that they are too fast
        private String unlocked = ""; // the salt of the last channel whose password they knew
        private String knows;       // the stored password that the one in this message fits to, see stretch
        private Word made;          // from a new password in this message
        private int reports;
        private final Set<String> wrote = new java.util.HashSet<>(); // to whom, so that they can answer
        private int counted;    // packets that are in the numbers already
        private volatile int spoken; // packets of 20 ms
        private volatile long active = System.nanoTime();
        private volatile long ping = -1;
        private double words = 25;
        private long lastWord = System.nanoTime();
        private Udp.Session udp;
        // read without the lock, for the sound
        private volatile int channel;
        private volatile boolean speaks;
        private volatile boolean hears;
        private int packets;
        private long second;

        private Guest(Wire wire, String host, String ip) {
            this.wire = wire;
            this.host = host;
            this.ip = ip;
        }

        // for the lines, see there
        int id() {
            return id;
        }

        int channel() {
            return channel;
        }

        boolean gone() {
            return gone;
        }

        String member() {
            return member;
        }

        String name() {
            return name;
        }

        String teamSpeak() {
            return teamSpeak;
        }

        /** 25 at once, then 5 in a second. */
        private boolean tooFast() {
            fill();
            return --words < 0;
        }

        private void fill() {
            long now = System.nanoTime();
            words = Math.min(25, words + (now - lastWord) / 1e9 * 5);
            lastWord = now;
        }

        private synchronized boolean tooLoud() {
            long now = System.nanoTime();
            if (now - second > 1_000_000_000L) {
                second = now;
                packets = 0;
            }
            return ++packets > 75; // 50 are usual
        }
    }

    /** Somebody may not do this, or it does not exist. The text goes to them. */
    private static final class No extends RuntimeException {
        private static final long serialVersionUID = 1L;

        No(String why) {
            super(why, null, false, false);
        }
    }

    private final Storage storage;
    private final ServerSettings settings;
    private final Shelf shelf;
    private final Journal journal;
    private final Sounds sounds;
    private final Boards boards;
    private final JsonMapper json = JsonMapper.builder().build();
    private final State state;
    private final Set<Guest> waiting = ConcurrentHashMap.newKeySet();
    private final Map<Integer, Guest> here = new ConcurrentHashMap<>();
    private final ScheduledExecutorService clock = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "shadow-clock");
        t.setDaemon(true);
        return t;
    });
    private int nextGuest = 1;
    private int ticks;
    private boolean changed;
    private boolean unsaved;
    private long failed = System.nanoTime(); // the database is asked again from then on
    private final Map<String, Integer> wrong = new java.util.HashMap<>(); // passwords in this minute, by the network they came from
    private final Map<String, Integer> fresh = new java.util.HashMap<>(); // people who were never here before, in this hour, by network
    private long hour = System.nanoTime();
    private final java.util.concurrent.Semaphore slow = new java.util.concurrent.Semaphore(Math.max(1, Runtime.getRuntime().availableProcessors() / 2));
    private volatile Udp udp;
    private volatile Tunnel tunnel; // null if there can be none
    private final Lines lines = new Lines(this);
    private int port;

    Hub(Storage storage, ServerSettings settings, Shelf shelf, Journal journal, Posts posts, Sounds sounds) {
        this.journal = journal;
        this.posts = posts;
        this.sounds = sounds;
        boards = new Boards(settings.data().resolve("boards"));
        postNumber = posts.newest();
        this.shelf = shelf;
        this.storage = storage;
        this.settings = settings;
        State old = storage.read();
        state = old == null ? fresh() : old;
        if (old == null) {
            storage.write(storage.changes(state)); // without a database it does not start
        } else {
            state.sort();
            state.channels.removeIf(c -> c.temporary && !c.main);
            state.channels.stream().filter(c -> c.parent != 0 && state.channel(c.parent) == null).forEach(c -> c.parent = 0);
        }
        boards.only(state.channels.stream().map(c -> c.id).collect(java.util.stream.Collectors.toSet()));
        clock.scheduleWithFixedDelay(this::tick, 100, 100, TimeUnit.MILLISECONDS);
        clock.scheduleWithFixedDelay(() -> {
            minute();
            shelf.sweep();
        }, 1, 1, TimeUnit.MINUTES);
        clock.scheduleWithFixedDelay(boards::tick, 1, 1, TimeUnit.SECONDS);
    }

    private static final int STRETCH = 5; // minutes in one row of the numbers
    private int minutes;
    private State.Metric metric = new State.Metric();
    private final java.util.concurrent.atomic.AtomicLong sent = new java.util.concurrent.atomic.AtomicLong();

    private synchronized void minute() {
        try {
            wrong.clear();
            if (System.nanoTime() - hour > TimeUnit.HOURS.toNanos(1)) {
                hour = System.nanoTime();
                fresh.clear();
            }
            here.values().forEach(this::count);
            here.values().forEach(g -> g.reports = 0);
            long old = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(30);
            unsaved |= state.mails.removeIf(m -> m.time < old);
            if (++minutes % STRETCH == 0) {
                metrics();
            }
            if (minutes % 60 == 1) {
                journal.sweep();
            }
        } catch (RuntimeException e) {
            LOG.error("The numbers failed", e);
        }
    }

    private void metrics() {
        State.Metric m = metric;
        metric = new State.Metric();
        metric.people = here.size();
        m.time = System.currentTimeMillis() / 60_000 * 60_000;
        m.sent = sent.getAndSet(0);
        journal.metric(m);
    }

    /** How long somebody spoke since the last time. */
    private void count(Guest g) {
        int now = g.spoken;
        int seconds = (now - g.counted) / 50;
        g.counted += seconds * 50;
        state.members.get(g.member).voice += seconds;
        metric.voice += seconds;
        unsaved |= seconds > 0;
    }

    Boards boards() {
        return boards;
    }

    /** Whether this one may do that in the channel where they are. */
    synchronized boolean may(Guest g, String node) {
        State.Channel c = state.channel(g.channel);
        if (node.equals("whiteboard.use") && c != null && !c.salt.isEmpty()) {
            return false; // it is kept here, and nothing of an encrypted channel can be read here
        }
        return !g.gone && has(g, node, state.channel(g.channel));
    }

    Lines lines() {
        return lines;
    }

    /** kbit/s of a video that this one may share where they are, or 0. */
    synchronized int video(Guest g) {
        return g.gone || !has(g, "video.share", state.channel(g.channel)) ? 0 : Math.max(0, settings.video());
    }

    void sent(long bytes) {
        sent.addAndGet(bytes);
    }

    private int slots() {
        return state.server.slots == null ? settings.slots() : state.server.slots;
    }

    private boolean hasPassword() {
        return state.server.password == null ? !settings.password().isEmpty() : !state.server.password.isEmpty();
    }

    private void log(String kind, Guest by, State.Member to, String text) {
        journal.add(kind, by == null ? null : state.members.get(by.member), to, quiet ? (text.isEmpty() ? "" : text + " ") + "(automation \"" + by.name + "\")" : text);
    }

    // ---- for the web panel, automations and bots

    /** Hears what happens, under the lock, so it only takes notes. */
    interface Ear {
        void heard(Map<String, Object> what);
    }

    private final List<Ear> ears = new java.util.concurrent.CopyOnWriteArrayList<>();
    private boolean quiet; // an automation does this, so no other one starts because of it

    void listen(Ear ear) {
        ears.add(ear);
    }

    void unlisten(Ear ear) {
        ears.remove(ear);
    }

    /** @param who it is about, or null */
    private void heard(String event, State.Member who, Object... more) {
        if (ears.isEmpty()) {
            return;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("event", event);
        m.put("time", System.currentTimeMillis());
        m.put("automatic", quiet);
        if (who != null) {
            m.putAll(facts(who));
        }
        for (int i = 0; i < more.length; i += 2) {
            m.put((String) more[i], more[i + 1]);
        }
        ears.forEach(e -> e.heard(m));
    }

    private Map<String, Object> facts(State.Member x) {
        Map<String, Object> m = new LinkedHashMap<>();
        Guest g = present(x.id);
        State.Channel c = g == null ? null : state.channel(g.channel);
        m.put("member", x.id);
        m.put("name", x.name);
        m.put("who", g == null ? 0 : g.id);
        m.put("channel", c == null ? 0 : c.id);
        m.put("channelName", c == null ? "" : c.name);
        m.put("groups", state.groups(x).stream().map(y -> y.id).toList());
        m.put("rank", state.rank(x));
        m.put("visits", x.visits);
        m.put("idle", g == null ? 0 : (System.nanoTime() - g.active) / 1_000_000_000L);
        m.put("online", g == null ? 0 : (System.currentTimeMillis() - g.connected) / 1000);
        m.put("muted", g != null && g.muted);
        m.put("away", g != null && g.away != null);
        return m;
    }

    /** Everybody who is here. */
    synchronized List<Map<String, Object>> people() {
        return here.values().stream().map(g -> facts(state.members.get(g.member))).toList();
    }

    /** What is known about one of them, or empty. */
    synchronized Map<String, Object> facts(String member) {
        State.Member x = state.members.get(member);
        return x == null ? Map.of() : facts(x);
    }

    private Guest present(String member) {
        return here.values().stream().filter(g -> g.member.equals(member)).findFirst().orElse(null);
    }

    synchronized boolean may(String member, String node) {
        State.Member m = state.members.get(member);
        long now = System.currentTimeMillis();
        return m != null && state.bans.stream().noneMatch(b -> b.member.equals(member) && (b.until == 0 || b.until > now)) && Permissions.allows(state.levels(m), node, List.of());
    }

    synchronized String name(String member) {
        State.Member m = state.members.get(member);
        return m == null ? "" : m.name;
    }

    /** What can be done without being here. */
    private static final Set<String> REMOTE = Set.of("say", "poke", "warn", "report", "about", "avatarDelete", "talk", "channelKick", "channelOwner", "banner", "channelPlace", "move", "channel",
            "channelDelete", "channelIconDelete", "channelGroup", "kick", "ban", "unban", "group", "groupEdit", "groupIconDelete", "groupNode", "memberNode", "inspect", "members", "groupDelete", "keyMake", "confirm", "release",
            "server", "slots", "clear", "sound", "soundEdit", "soundDelete", "upload", "info", "rule", "ruleOn", "ruleDelete", "bot", "botToken", "botDelete", "bots");

    /**
     * Does something as this member, with the rights they have now, though they may not be here themselves.
     *
     * @param name for the others, or null for their own
     * @param auto whether it comes from an automation
     * @return what the server would have told them
     */
    List<JsonNode> as(String member, String name, boolean auto, JsonNode m) {
        List<JsonNode> said = java.util.Collections.synchronizedList(new ArrayList<>());
        Guest g = ghost(member, name, t -> said.add(json.readTree(t)));
        stretch(g, m);
        synchronized (this) {
            as(g, auto, m);
        }
        return said;
    }

    private void as(Guest g, boolean auto, JsonNode m) {
        try {
            String kind = m.path("t").asString("");
            if (!REMOTE.contains(kind)) {
                throw new No("This is not possible here.");
            }
            quiet = auto;
            act(g, kind, m);
        } catch (No e) {
            tell(g, "event", "tone", "bad", "text", e.getMessage());
        } finally {
            quiet = false;
        }
    }

    private Guest ghost(String member, String name, java.util.function.Consumer<String> told) {
        Guest g = new Guest(new Wire() {
            @Override
            public void text(String message) {
                told.accept(message);
            }

            @Override
            public void sound(byte[] packet) { }

            @Override
            public void ping() { }

            @Override
            public void close() { }
        }, "", "");
        g.member = member;
        g.name = name == null ? name(member) : name;
        return g;
    }

    /** The whole picture, as this member sees it. */
    synchronized String look(String member) {
        return picture(ghost(member, null, t -> { }));
    }

    /** Sends a code to each person at this address who may use the web panel. @return whose code it is */
    synchronized Map<String, String> invite(java.util.function.Predicate<String> address, java.util.function.Supplier<String> code) {
        Map<String, String> codes = new java.util.HashMap<>();
        for (Guest g : here.values()) {
            if (address.test(g.ip) && has(g, "web.login")) {
                String c = code.get();
                codes.put(c, g.member);
                tell(g, "code", "code", c);
            }
        }
        return codes;
    }

    /** All about one person, for somebody who looks after the server; empty if they are not known. */
    synchronized Map<String, Object> person(String viewer, String member) {
        State.Member x = state.members.get(member);
        if (x == null) {
            return Map.of();
        }
        Map<String, Object> m = facts(x);
        Guest g = present(member);
        long now = g == null ? 0 : (System.currentTimeMillis() - g.connected) / 1000;
        m.put("teamSpeak", x.teamSpeak);
        m.put("confirmed", x.confirmed);
        m.put("about", x.about);
        m.put("avatar", x.avatar);
        m.put("first", x.first);
        m.put("seen", x.seen);
        m.put("allOnline", x.online + now);
        m.put("voice", x.voice);
        m.put("messages", x.messages);
        m.put("until", x.groups);
        if (g != null) {
            m.put("client", g.client);
            m.put("platform", g.platform);
            m.put("ping", g.ping);
            if (may(viewer, "server.address")) {
                m.put("address", g.ip);
            }
        }
        return m;
    }

    /** The numbers that are not written yet. */
    synchronized State.Metric now() {
        State.Metric m = new State.Metric();
        m.time = System.currentTimeMillis();
        m.people = Math.max(metric.people, here.size());
        m.messages = metric.messages;
        m.files = metric.files;
        m.voice = metric.voice;
        m.sent = sent.get();
        m.joined = metric.joined;
        return m;
    }

    /** The most active ones. */
    synchronized List<Map<String, Object>> active() {
        long now = System.currentTimeMillis();
        Map<String, Long> visit = new java.util.HashMap<>();
        here.values().forEach(g -> visit.put(g.member, (now - g.connected) / 1000));
        return state.members.values().stream().sorted(java.util.Comparator.comparingLong(x -> -x.online - visit.getOrDefault(x.id, 0L))).limit(100).map(x -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("member", x.id);
            m.put("name", x.name);
            m.put("online", x.online + visit.getOrDefault(x.id, 0L));
            m.put("voice", x.voice);
            m.put("messages", x.messages);
            m.put("visits", x.visits);
            return m;
        }).toList();
    }

    /** For the log: something that was done past {@link #as}. */
    synchronized void note(String kind, String by, String to, String text) {
        journal.add(kind, state.members.get(by), state.members.get(to), text);
    }

    /** The member behind the word of a bot, or null. */
    synchronized String bot(String word) {
        String hash = Secrets.hash(word);
        State.Member m = state.members.values().stream().filter(x -> x.token.equals(hash)).findFirst().orElse(null);
        if (m == null || word.isEmpty()) {
            return null;
        }
        long now = System.currentTimeMillis();
        if (now - m.seen > 60_000) {
            m.seen = now;
            unsaved = true;
        }
        return m.id;
    }

    private State.Member bot(Guest g, JsonNode m) {
        need(g, "bot.edit");
        State.Member x = member(m);
        if (x.token.isEmpty()) {
            throw new No("This is no bot.");
        }
        manage(g, x); // whoever has the word can do what the bot can
        return x;
    }

    private void token(Guest g, State.Member x) {
        String word = "shadow_" + Secrets.text(Secrets.random(30));
        x.token = Secrets.hash(word);
        unsaved = true;
        heard("bot", null);
        tell(g, "bot", "member", x.id, "token", word);
    }

    /** An automation as it is now. */
    record Rule(int id, String name, String author, String authorName, boolean on, String body, String memory) {}

    synchronized List<Rule> rules() {
        return state.rules.stream().map(r -> new Rule(r.id, r.name, r.author, name(r.author), r.on, r.body, r.memory)).toList();
    }

    synchronized void remember(int rule, String memory) {
        state.rules.stream().filter(r -> r.id == rule && memory.length() <= 40_000).forEach(r -> {
            r.memory = memory;
            unsaved = true;
        });
    }

    private State.Rule rule(Guest g, JsonNode m) {
        need(g, "rules.edit");
        State.Rule r = state.rules.stream().filter(x -> x.id == m.path("rule").asInt(0)).findFirst().orElseThrow(() -> new No("This automation does not exist any more."));
        if (!r.author.equals(g.member) && state.members.containsKey(r.author)) {
            above(g, state.members.get(r.author));
        }
        return r;
    }

    /** Whoever changes one becomes its author, so nobody gets more rights through somebody else's. */
    private void rule(Guest g, State.Rule old, JsonNode m) {
        need(g, "rules.edit");
        JsonNode body = m.path("body");
        String text = json.writeValueAsString(body);
        String name = line(m.path("name").asString(""), 60);
        if (name.isEmpty() || !body.isObject() || text.length() > 40_000) {
            throw new No(name.isEmpty() ? "An automation needs a name." : "The automation is too long.");
        }
        if (body.has("code")) {
            need(g, "rules.script");
        }
        State.Rule r = old == null ? new State.Rule() : old;
        if (old == null) {
            if (state.rules.size() >= 200) {
                throw new No("There are too many automations.");
            }
            r.id = state.server.next++;
            state.rules.add(r);
        }
        r.name = name;
        r.author = g.member;
        r.body = text;
        r.on = m.path("on").asBoolean(true);
        unsaved = true;
        log("rule", g, null, (old == null ? "Made " : "Changed ") + name);
        heard("rules", null);
        tell(g, "rule", "rule", r.id);
    }

    private State fresh() {
        State s = settings.template() == null ? plain() : Template.read(settings.template(), shelf::keep);
        s.server.name = s.server.name.isEmpty() ? line(settings.name(), 60) : s.server.name;
        State.Group admin = s.top();
        String key = Secrets.text(Secrets.random(18));
        s.keys.put(Secrets.hash(key), new State.Key(Secrets.hash(key), admin.id));
        LOG.info("----------------------------------------------------------------");
        LOG.info("First start. Privilege key for the group {}, works once:", admin.name);
        LOG.info("    {}", key);
        LOG.info("In TeamSpeak: Connect, address shadow://..., More, One-Time Privilege Key");
        LOG.info("----------------------------------------------------------------");
        return s;
    }

    /** Without a template. */
    private State plain() {
        State s = new State();
        s.server.name = line(settings.name(), 60);
        s.server.welcome = "Welcome to " + s.server.name;
        State.Channel c = new State.Channel();
        c.id = s.server.next++;
        c.name = "Lobby";
        c.main = true;
        s.channels.add(c);
        State.Group everybody = group(s, "Everybody", 0, null, "voice.speak", "video.share", "sounds.play", "whiteboard.use", "chat.*", "files.send", "channel.join", "channel.create.temporary", "member.report");
        everybody.everybody = true;
        State.Group moderator = group(s, "Moderator", 50, everybody, "voice.talkpower", "sounds.*", "channel.*", "member.*", "group.give", "server.log", "web.*");
        group(s, "Server Admin", 100, moderator, "*");
        group(s, "Channel Admin", 20, null, "channel.*", "voice.*", "chat.channel", "member.move", "member.kick.channel", "group.give").channel = true;
        group(s, "Voice", 10, null, "voice.*").channel = true;
        return s;
    }

    private static State.Group group(State s, String name, int rank, State.Group parent, String... nodes) {
        State.Group g = new State.Group();
        g.id = s.server.next++;
        g.name = name;
        g.rank = rank;
        g.parent = parent == null ? 0 : parent.id;
        g.nodes.addAll(List.of(nodes));
        s.groups.add(g);
        return g;
    }

    private final long began = System.currentTimeMillis();

    /** @param own the address it listens on, or empty for all */
    void started(int at, boolean withUdp, String own) {
        port = at;
        if (withUdp) {
            try {
                udp = new Udp(at, this);
            } catch (IOException e) {
                LOG.warn("No UDP on port {}, sound goes over the connection: {}", at, e.getMessage());
            }
        }
        LOG.info("\"{}\" listens on port {}{}", state.server.name, at, udp == null ? "" : ", TCP and UDP");
        if (settings.tunnel() && !settings.tls().equals("off")) { // clients want TLS, also through the tunnel
            java.net.InetSocketAddress here = own.isBlank() || own.equals("0.0.0.0") || own.equals("::") ? new java.net.InetSocketAddress("127.0.0.1", at) : new java.net.InetSocketAddress(own, at);
            tunnel = new Tunnel(settings.data(), here);
            if (tunnel.wanted()) {
                tunnel(null, true, false);
            }
        }
    }

    /** Takes some seconds, so not here. @param by null for the server itself */
    private void tunnel(Guest by, boolean on, boolean fresh) {
        Tunnel t = tunnel;
        Thread.ofPlatform().daemon().name("shadow-tunnel-switch").start(() -> {
            String problem = null;
            for (long wait = 1; ; wait = Math.min(60, wait * 2)) {
                try {
                    if (!on) {
                        t.stop();
                    } else if (by != null || t.wanted()) {
                        t.start(fresh);
                    }
                    break;
                } catch (IOException | RuntimeException e) {
                    LOG.warn("The tunnel did not work: {}", e.getMessage());
                    problem = "The tunnel did not work. The log of the server says why.";
                    if (by != null) {
                        break;
                    }
                }
                try {
                    TimeUnit.SECONDS.sleep(wait); // the network may come later than the server
                } catch (InterruptedException e) {
                    return;
                }
            }
            synchronized (this) {
                changed = true;
                if (by != null) {
                    tell(by, "event", "tone", problem == null ? "good" : "bad", "text", problem != null ? problem : on ? "The tunnel is open: shadow://" + t.address() : "The tunnel is closed.");
                }
            }
        });
    }

    /** Before the web server closes the connections itself. */
    void stop() {
        clock.shutdown(); // not in the middle of writing
        try {
            clock.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        boolean somebody;
        synchronized (this) {
            somebody = !here.isEmpty();
            for (Guest g : here.values()) {
                over(g);
                tell(g, "bye", "text", "The server was stopped.", "again", true);
                g.wire.close();
            }
            failed = System.nanoTime();
        }
        lines.stop();
        boards.stop();
        synchronized (this) {
            metrics();
        }
        journal.flush();
        save();
        if (tunnel != null) {
            tunnel.close();
        }
        if (udp != null) {
            udp.close();
        }
        try {
            Thread.sleep(somebody ? 500 : 0); // for the last message
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void tick() {
        try {
            synchronized (this) {
                for (Guest g : waiting) {
                    if (System.nanoTime() - g.since > LOGIN) {
                        waiting.remove(g);
                        g.wire.close();
                    }
                }
                if (++ticks % 10 == 0) {
                    expire();
                }
                if (ticks % 50 == 0) {
                    here.values().forEach(g -> g.wire.ping());
                }
                if (changed) {
                    changed = false;
                    here.values().forEach(g -> g.wire.text(picture(g)));
                }
            }
            lines.tick();
            save();
        } catch (RuntimeException e) {
            LOG.error("The server failed", e);
        }
    }

    /** Writes without the lock, so that nobody waits for the database. */
    private void save() {
        Storage.Changes changes;
        synchronized (this) {
            if (!unsaved || System.nanoTime() - failed < 0) {
                return;
            }
            unsaved = false;
            changes = storage.changes(state);
        }
        try {
            storage.write(changes);
        } catch (RuntimeException e) {
            LOG.error("The database did not take the changes, trying again in 10 seconds", e);
            synchronized (this) {
                unsaved = true;
                failed = System.nanoTime() + 10_000_000_000L;
            }
        }
    }

    // ---- what is sent

    private void tell(Guest to, String kind, Object... pairs) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("t", kind);
        for (int i = 0; i < pairs.length; i += 2) {
            m.put((String) pairs[i], pairs[i + 1]);
        }
        to.wire.text(json.writeValueAsString(m));
    }

    /** @param tone normal, good or bad */
    private void event(Collection<Guest> to, String tone, String text) {
        to.forEach(g -> tell(g, "event", "tone", tone, "text", text));
    }

    private String codec() {
        return state.server.codec == null ? settings.codec() : state.server.codec;
    }

    private String picture(Guest to) {
        Map<String, Object> all = new LinkedHashMap<>();
        all.put("t", "state");
        all.put("name", state.server.name);
        all.put("slots", slots());
        all.put("password", hasPassword());
        all.put("you", to.id);
        all.put("largest", shelf.largest());
        all.put("video", video(to));
        all.put("codec", codec());
        all.put("started", began);
        all.put("version", java.util.Objects.requireNonNullElse(Hub.class.getPackage().getImplementationVersion(), ""));
        State.Member you = state.members.get(to.member);
        List<Permissions.Level> levels = state.levels(you);
        all.put("rank", state.rank(you));
        all.put("may", known(levels, null, false));
        all.put("groups", state.groups.stream().sorted(java.util.Comparator.comparing((State.Group g) -> g.channel).thenComparingInt(g -> -g.rank)).map(g -> {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("id", g.id);
            x.put("name", g.name);
            x.put("rank", g.rank);
            x.put("parent", g.parent);
            x.put("prefix", g.prefix);
            x.put("icon", g.icon);
            x.put("everybody", g.everybody);
            x.put("channel", g.channel);
            x.put("give", !g.everybody && !g.channel && (has(to, "group.give") || has(to, "group.give." + g.id)) && over(to, g));
            x.put("edit", has(to, "group.edit") && over(to, g));
            return x;
        }).toList());
        boolean scoped = levels.stream().anyMatch(l -> l.grants().stream().anyMatch(g -> g.channel() != 0)) || state.channels.stream().anyMatch(c -> c.joinRank + c.lookRank + c.readRank > 0);
        if (to.id == 0) { // the web panel; clients hear it when it changes
            Object[] s = sounds();
            all.put("sounds", s[5]);
            all.put("mostSounds", s[1]);
        }
        all.put("banner", state.server.banner);
        all.put("bannerLink", state.server.bannerLink);
        List<Object> channels = new ArrayList<>();
        for (State.Channel c : state.channels) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("id", c.id);
            x.put("parent", c.parent);
            x.put("name", c.name);
            x.put("topic", c.topic);
            x.put("locked", !c.password.isEmpty());
            if (!c.salt.isEmpty()) {
                x.put("salt", c.salt);
            }
            x.put("limit", c.limit);
            boolean reads = state.allows(levels, "channel.description", c);
            x.put("description", reads ? c.description : "");
            if (!reads && !c.description.isEmpty()) {
                x.put("secret", true);
            }
            if (!sees(to, c.id, levels)) {
                x.put("hidden", true);
            }
            x.put("icon", c.icon);
            List<Integer> gives = state.groups.stream().filter(r -> r.channel && gives(to, r, c, levels)).map(r -> r.id).toList();
            if (!gives.isEmpty()) {
                x.put("gives", gives);
            }
            x.put("main", c == state.main());
            x.put("temporary", c.temporary);
            x.put("moderated", c.moderated);
            RANKS.forEach((name, r) -> {
                if (r.get().applyAsInt(c) > 0) {
                    x.put(name, r.get().applyAsInt(c));
                }
            });
            if (c.talkRank > 0 && state.rank(state.members.get(to.member)) >= c.talkRank) {
                x.put("talks", true);
            }
            x.put("text", c.text);
            State.Member owner = state.members.get(c.owner);
            x.put("owner", owner == null ? "" : owner.name);
            boolean yours = owns(to, c);
            x.put("yours", yours);
            if (scoped || yours) { // else it is as everywhere
                x.put("may", known(levels, c, yours));
            }
            channels.add(x);
        }
        all.put("channels", channels);
        List<Object> people = new ArrayList<>();
        boolean confirms = has(to, "member.confirm");
        for (Guest g : here.values()) {
            State.Member m = state.members.get(g.member);
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("id", g.id);
            p.put("member", g.member);
            p.put("name", g.name);
            p.put("key", m.key);
            p.put("box", m.box);
            p.put("channel", sees(to, g.channel, levels) ? g.channel : 0); // that they are here is no secret
            p.put("muted", g.muted);
            p.put("deaf", g.deaf);
            p.put("since", g.connected);
            p.put("client", g.client + (g.platform.isEmpty() ? "" : " on " + g.platform));
            p.put("teamSpeak", g.teamSpeak);
            p.put("confirmed", m.confirmed && !g.teamSpeak.isEmpty());
            p.put("groups", m.groups.keySet());
            State.Channel in = state.channel(g.channel);
            if (in != null && !in.salt.isEmpty() && !g.unlocked.equals(in.salt)) {
                p.put("keyless", true);
            }
            State.Group room = sees(to, g.channel, levels) ? state.group(m, state.channel(g.channel)) : null;
            if (room != null) {
                p.put("room", room.id);
            }
            State.Expected past = confirms && !m.confirmed ? state.expected.get(g.teamSpeak) : null;
            if (past != null) {
                p.put("expected", String.join(", ", past.groups.stream().map(state::group).filter(java.util.Objects::nonNull).map(x -> x.name).toList()));
            }
            List<Permissions.Level> theirs = state.levels(m);
            if (Permissions.allows(theirs, "quiet.poke", List.of()) || Permissions.allows(theirs, "quiet.chat", List.of())) {
                p.put("quiet", true);
            }
            p.put("prefix", state.groups(m).stream().filter(x -> !x.prefix.isEmpty()).max(java.util.Comparator.comparingInt(x -> x.rank)).map(x -> x.prefix).orElse(""));
            p.put("rank", state.rank(m));
            p.put("about", m.about);
            p.put("avatar", m.avatar);
            p.put("away", g.away != null);
            p.put("awayText", g.away == null ? "" : g.away);
            p.put("talk", g.talk);
            p.put("asks", g.asks);
            people.add(p);
        }
        all.put("people", people);
        if (tunnel != null && has(to, "server.tunnel")) {
            all.put("tunnel", tunnel.address());
        }
        if (has(to, "member.ban")) {
            long now = System.currentTimeMillis();
            all.put("bans", state.bans.stream().filter(b -> b.until == 0 || b.until > now)
                    .map(b -> Map.of("member", b.member, "name", b.name, "reason", b.reason, "until", b.until)).toList());
        }
        return json.writeValueAsString(all);
    }

    // ---- rights

    record Number(java.util.function.ToIntFunction<State.Channel> get, java.util.function.ObjIntConsumer<State.Channel> set) {}

    /** The numbers of a channel that are compared with the rank of people, by their name in messages and in the template. */
    static final Map<String, Number> RANKS = new java.util.TreeMap<>(Map.of(
            "rankJoin", new Number(c -> c.joinRank, (c, n) -> c.joinRank = n), "rankLook", new Number(c -> c.lookRank, (c, n) -> c.lookRank = n),
            "rankRead", new Number(c -> c.readRank, (c, n) -> c.readRank = n), "rankTalk", new Number(c -> c.talkRank, (c, n) -> c.talkRank = n)));

    /** Whether somebody may talk in a moderated channel. */
    private boolean talks(Guest g, State.Channel c) {
        return g.talk || c.talkRank > 0 && state.rank(state.members.get(g.member)) >= c.talkRank || has(g, "voice.talkpower", c);
    }

    /** What comes with a channel of one's own. */
    private static final Set<String> OWNER = Set.of("channel.edit", "channel.delete", "channel.join", "channel.join.locked", "channel.join.full", "voice.speak", "voice.talkpower",
            "member.kick.channel", "group.give", "channel.look", "channel.description");

    private boolean has(Guest g, String node) {
        return Permissions.allows(state.levels(state.members.get(g.member)), node, List.of());
    }

    private boolean has(Guest g, String node, State.Channel c) {
        return OWNER.contains(node) && owns(g, c) || state.allows(state.levels(state.members.get(g.member)), node, c);
    }

    /** All that this server asks for and that is allowed there. */
    private List<String> known(List<Permissions.Level> levels, State.Channel c, boolean yours) {
        return Permissions.KNOWN.keySet().stream().filter(n -> yours && OWNER.contains(n) || state.allows(levels, n, c)).toList();
    }

    private void need(Guest g, String node) {
        need(g, node, null);
    }

    private void need(Guest g, String node, State.Channel c) {
        if (!has(g, node, c)) {
            Permissions.Decision d = c == null ? null : state.decide(state.levels(state.members.get(g.member)), node, c);
            if (d != null && d.level().name().startsWith("needs rank ") && d.level().grants().isEmpty()) {
                throw new No("This channel " + d.level().name() + " or higher (" + node + ").");
            }
            throw new No("You do not have the right to do this" + (c == null ? "" : " here") + " (" + node + ").");
        }
    }

    /** Whether they made this channel or one above it. The default channel belongs to nobody. */
    private boolean owns(Guest g, State.Channel c) {
        for (State.Channel x = c; x != null; x = state.channel(x.parent)) {
            if (x.owner.equals(g.member) && !c.main) {
                return true;
            }
        }
        return false;
    }

    /** Whether they see who is in this channel. Everybody sees who is with them. */
    private boolean sees(Guest g, int channel, List<Permissions.Level> levels) {
        State.Channel c = state.channel(channel);
        return c == null || g.channel == channel && g.id != 0 || owns(g, c) || state.allows(levels, "channel.look", c);
    }

    private boolean sees(Guest g, int channel) {
        return sees(g, channel, state.levels(state.members.get(g.member)));
    }

    /** Whether they may give this group in this channel: it is below them, or below the one they have there, or the channel is theirs. */
    private boolean gives(Guest g, State.Group group, State.Channel c, List<Permissions.Level> levels) {
        boolean yours = owns(g, c);
        if (!yours && !Permissions.allows(levels, "group.give", state.path(c))) {
            return false;
        }
        State.Member m = state.members.get(g.member);
        State.Group own = state.group(m, c);
        return (yours || state.rank(m) > group.rank || own != null && own.rank > group.rank)
                && state.brings(group).stream().allMatch(x -> yours && OWNER.contains(x.node()) || Permissions.covers(levels, x, state.path(c)));
    }

    /** Some want quiet. An answer to them is always possible. */
    private void disturb(Guest g, State.Member other, String node) {
        if (!other.id.equals(g.member) && !has(g, "member.disturb") && Permissions.allows(state.levels(other), node, List.of())
                && here.values().stream().noneMatch(x -> x.member.equals(other.id) && x.wrote.contains(g.member))) {
            throw new No("\"" + other.name + "\" wants quiet" + (node.equals("quiet.poke") ? " and cannot be poked." : " and gets no messages."));
        }
    }

    /** Nobody acts on somebody with a higher rank. */
    private void above(Guest g, State.Member other) {
        if (state.rank(other) > state.rank(state.members.get(g.member))) {
            throw new No("This person has a higher rank than you.");
        }
    }

    /** Groups are managed from above. Only the one at the top has nobody above it, so its members do it themselves. */
    private boolean over(Guest g, State.Group group) {
        State.Member m = state.members.get(g.member);
        return state.rank(m) > group.rank || group == state.top() && state.groups(m).contains(group);
    }

    /** The same for a person: groups and permissions come from somebody with a higher rank. */
    private void manage(Guest g, State.Member other) {
        State.Member m = state.members.get(g.member);
        if (other != m && state.rank(m) <= state.rank(other) && !state.groups(m).contains(state.top())) {
            throw new No("This person does not have a lower rank than you.");
        }
    }

    /** Nobody gives, takes or forbids what they do not have. */
    private void holds(Guest g, Permissions.Grant grant) {
        if (!Permissions.covers(state.levels(state.members.get(g.member)), grant, state.path(state.channel(grant.channel())))) {
            throw new No("You can only give or forbid what you may do yourself (" + grant.node() + ").");
        }
    }

    // ---- coming and going

    Guest arrived(Wire wire, String host, String ip) {
        Guest g = new Guest(wire, host, ip);
        if (waiting.size() > 1000) {
            wire.close();
        } else if (crowded(ip)) {
            tell(g, "bye", "text", "There are too many connections from your address already. The operator of the server can allow more with shadow.connections.", "again", false);
            wire.close();
        } else {
            waiting.add(g);
        }
        return g;
    }

    /** Whether one address has all the connections it may have. */
    private boolean crowded(String ip) {
        String network = Panel.network(ip);
        return settings.connections() > 0 && !Panel.near(ip)
                && java.util.stream.Stream.concat(waiting.stream(), here.values().stream()).filter(g -> Panel.network(g.ip).equals(network)).count() >= settings.connections();
    }

    /** A new password as it is stored. */
    private record Word(String salt, String stored) {}

    /** Passwords take long on purpose. That is done here, before the lock, so that nobody else waits for it. */
    private void stretch(Guest g, JsonNode m) {
        g.knows = null;
        g.made = null;
        String kind = m.path("t").asString("");
        String given = m.path("password").asString("");
        if (given.isEmpty()) {
            return;
        }
        String stored = "";
        synchronized (this) {
            g.fill();
            if (g.gone || g.words < 1) {
                return; // it is not listened to anyway
            }
            if (kind.equals("login") && g.id == 0 && g.key != null) {
                stored = state.server.password;
            } else if (g.id != 0 && (kind.equals("join") || kind.equals("unlock"))) {
                State.Channel c = state.channel(m.path("channel").asInt(0));
                stored = c == null ? "" : c.password;
            }
            if (tooWrong(g)) {
                return;
            }
        }
        boolean makes = !g.member.isEmpty() && (kind.equals("server") || kind.equals("channel"));
        if (!makes && (stored == null || stored.isEmpty())) {
            return;
        }
        slow.acquireUninterruptibly(); // some of the computer is left for the sound
        try {
            if (!makes) {
                g.knows = Secrets.matches(given, stored) ? stored : null;
            } else if (kind.equals("server")) {
                g.made = new Word("", Secrets.password(given));
            } else {
                String salt = m.path("salt").asString("");
                if (!salt.matches("[A-Za-z0-9_-]{22}")) { // not from a client that keeps the password for itself, such as a bot
                    salt = Secrets.text(Secrets.random(16));
                    given = Secrets.word(given, salt);
                }
                g.made = new Word(salt, Secrets.password(given));
            }
        } finally {
            slow.release();
        }
    }

    private boolean tooWrong(Guest g) {
        return wrong.getOrDefault(Panel.network(g.ip), 0) >= 30;
    }

    /** Whether the password in this message was right; the wrong ones are counted. */
    private boolean right(Guest g, boolean fits) {
        boolean good = fits && !tooWrong(g);
        if (!good) {
            wrong.merge(Panel.network(g.ip), 1, Integer::sum);
        }
        return good;
    }

    private static Word made(Guest g) {
        if (g.made == null) {
            throw new No("That was too fast for the server. Try again in a moment.");
        }
        return g.made;
    }

    void left(Guest g) {
        synchronized (this) {
            waiting.remove(g);
            leave(g, null);
        }
    }

    private void leave(Guest g, String how) {
        if (g.gone || g.id == 0) {
            g.gone = true;
            return;
        }
        g.gone = true;
        here.remove(g.id);
        if (udp != null) {
            udp.close(g.udp);
        }
        over(g);
        log("leave", g, null, how == null ? "" : how);
        heard("leave", state.members.get(g.member), "text", how == null ? "" : how);
        unsaved = changed = true;
        event(here.values(), how == null ? "normal" : "bad", "\"" + g.name + "\" " + (how == null ? "disconnected" : how));
        sweep();
    }

    /** Puts the numbers of this visit into the book. */
    private void over(Guest g) {
        State.Member m = state.members.get(g.member);
        count(g);
        m.seen = System.currentTimeMillis();
        m.online += Math.max(0, m.seen - g.connected) / 1000;
        unsaved = true;
    }

    void ping(Guest g, long milliseconds) {
        g.ping = milliseconds;
    }

    void text(Guest g, String message) {
        JsonNode read = null;
        try {
            read = json.readTree(message);
            stretch(g, read);
        } catch (RuntimeException e) {
            LOG.debug("A message that is not understood", e); // the answer is below
        }
        synchronized (this) {
            if (g.gone) {
                return;
            }
            try {
                JsonNode m = java.util.Objects.requireNonNull(read);
                String kind = m.path("t").asString("");
                if (kind.equals("here")) {
                    return;
                }
                if (g.id == 0) {
                    login(g, kind, m);
                    return;
                }
                if (g.tooFast()) {
                    if (g.words < -200) {
                        out(g, "You sent too much.", false);
                    } else if (System.currentTimeMillis() - g.slowed > 3000) { // else it looks as if nothing had happened
                        g.slowed = System.currentTimeMillis();
                        tell(g, "event", "tone", "bad", "text", "That was too fast for the server. Try again in a moment.");
                    }
                    return;
                }
                act(g, kind, m);
            } catch (No e) {
                if (g.id == 0) {
                    out(g, e.getMessage(), false);
                } else {
                    tell(g, "event", "tone", "bad", "text", e.getMessage());
                }
            } catch (RuntimeException e) {
                LOG.debug("A message that is not understood", e);
                if (g.id == 0) {
                    out(g, "The server did not understand this client.", false);
                }
            }
        }
    }

    /** Ends the connection and says why. */
    private void out(Guest g, String why, boolean again) {
        tell(g, "bye", "text", why, "again", again);
        waiting.remove(g);
        leave(g, null);
        g.wire.close();
    }

    private void login(Guest g, String kind, JsonNode m) {
        if (kind.equals("hello") && g.key == null) {
            if (m.path("v").asInt(0) != VERSION) {
                throw new No("Server and module have different versions. This server speaks version " + VERSION + ".");
            }
            g.key = Secrets.bytes(m.path("key").asString(""));
            g.challenge = Secrets.text(Secrets.random(24));
            tell(g, "prove", "nonce", g.challenge, "password", hasPassword());
            return;
        }
        if (!kind.equals("login") || g.key == null) {
            throw new No("The server did not understand this client.");
        }
        // with the address in it, another server cannot use the signature here
        String address = m.path("address").asString("").toLowerCase(java.util.Locale.ROOT);
        if (!address.equalsIgnoreCase(g.host) && settings.addresses().stream().noneMatch(address::equalsIgnoreCase)
                && !(tunnel != null && g.ip.equals(Tunnel.FROM) && address.equals(tunnel.address()))) {
            throw new No("This server does not know the address \"" + line(address, 100) + "\". Its operator can add it to shadow.addresses.");
        }
        if (!Secrets.signed(g.key, "shadow-login|" + address + "|" + g.challenge, Secrets.bytes(m.path("signature").asString("")))) {
            throw new No("The identity could not be proved.");
        }
        String member = Secrets.hash(g.key);
        String teamSpeak = m.path("teamSpeak").asString("");
        teamSpeak = teamSpeak.matches("[A-Za-z0-9+/]{27}=") ? teamSpeak : "";
        long now = System.currentTimeMillis();
        for (State.Ban b : state.bans) {
            if ((b.until == 0 || b.until > now) && (b.member.equals(member) || !b.teamSpeak.isEmpty() && b.teamSpeak.equals(teamSpeak))) {
                throw new No("You are banned from this server" + (b.reason.isEmpty() ? "." : ": " + b.reason));
            }
        }
        if (hasPassword()) {
            if (tooWrong(g)) {
                throw new No("Too many wrong passwords. Try again in a minute.");
            }
            if (!right(g, state.server.password == null ? Secrets.same(settings.password(), m.path("password").asString("")) : state.server.password.equals(g.knows))) {
                throw new No("The password is wrong.");
            }
        }
        for (Guest other : List.copyOf(here.values())) {
            if (other.member.equals(member)) {
                out(other, "You connected again from somewhere else.", false);
            }
        }
        if (slots() > 0 && here.size() >= slots()) {
            throw new No("The server is full.");
        }
        if (!state.members.containsKey(member) && !Panel.near(g.ip) && fresh.merge(Panel.network(g.ip), 1, Integer::sum) > NEW) {
            throw new No("Too many new people came from your address. Try again in an hour.");
        }
        State.Member known = state.member(member);
        if (!teamSpeak.isEmpty() && !teamSpeak.equals(known.teamSpeak)) {
            String wanted = teamSpeak;
            boolean taken = state.members.values().stream().anyMatch(x -> x != known && x.teamSpeak.equals(wanted));
            if (taken) {
                teamSpeak = "";
                tell(g, "event", "tone", "bad", "text", "Your TeamSpeak identity belongs to somebody else on this server, so it is not shown. An admin can release it.");
            } else {
                known.teamSpeak = teamSpeak;
                known.confirmed = false;
            }
        }
        g.teamSpeak = known.teamSpeak;
        g.member = member;
        g.name = free(m.path("name").asString(""), null);
        known.name = g.name;
        g.connected = known.seen = now;
        String box = m.path("box").asString("");
        if (!box.matches("[A-Za-z0-9_-]{43}\\.[A-Za-z0-9_-]{86}") || !Secrets.signed(g.key, "shadow-box|" + box.substring(0, 43), Secrets.bytes(box.substring(44)))) {
            throw new No("The key for private messages is missing.");
        }
        known.key = Secrets.text(g.key);
        known.box = box;
        g.client = line(m.path("client").asString(""), 40);
        g.platform = line(m.path("platform").asString(""), 40);
        known.first = known.first == 0 ? now : known.first;
        known.visits++;
        waiting.remove(g);
        g.id = nextGuest++;
        g.channel = state.main().id;
        hears(g);
        Udp u = udp;
        if (u != null) {
            g.udp = u.open(g);
            tell(g, "welcome", "name", state.server.name, "text", state.server.welcome, "permissions", KNOWN, "udp",
                    Map.of("port", port, "session", g.udp.number, "up", Secrets.text(g.udp.up), "down", Secrets.text(g.udp.down)));
        } else {
            tell(g, "welcome", "name", state.server.name, "text", state.server.welcome, "permissions", KNOWN);
        }
        event(here.values(), "normal", "\"" + g.name + "\" connected");
        here.put(g.id, g);
        metric.people = Math.max(metric.people, here.size());
        metric.joined++;
        log("join", g, null, "");
        heard("join", known);
        unsaved = changed = true;
        tell(g, "sounds", sounds());
        for (State.Mail x : state.mails.stream().filter(x -> x.receiver.equals(member)).toList()) {
            State.Member from = state.members.get(x.sender);
            if (from == null) {
                tell(g, "mail", "member", "", "name", x.name, "text", x.text, "time", x.time);
            } else {
                tell(g, "mail", "member", x.sender, "name", x.name, "key", from.key, "box", from.box, "sealed", x.text, "time", x.time);
            }
            state.mails.remove(x);
        }
        State.Expected past = known.confirmed ? null : state.expected.get(g.teamSpeak);
        if (past != null) {
            event(here.values().stream().filter(x -> x != g && has(x, "member.confirm")).toList(), "good", "\"" + g.name + "\" has the TeamSpeak identity of \"" + past.name
                    + "\", who has groups here from before. They come once you confirm the identity.");
            event(List.of(g), "good", "Welcome back, " + past.name + ". You get your groups from before once somebody of the team has confirmed your TeamSpeak identity.");
        }
        String key = m.path("key").asString("").strip();
        if (!key.isEmpty()) {
            try {
                use(g, key);
            } catch (No e) {
                tell(g, "event", "tone", "bad", "text", e.getMessage());
            }
        }
    }

    /** Names are different, and never look like something else. */
    private String free(String wanted, Guest self) {
        String name = line(wanted, 30);
        name = name.isEmpty() ? "Somebody" : name;
        String now = name;
        for (int i = 1; ; i++) {
            String test = now;
            if (here.values().stream().noneMatch(g -> g != self && g.name.equalsIgnoreCase(test))) {
                return now;
            }
            now = name + i;
        }
    }

    private static String line(String text, int longest) {
        String clean = text.replaceAll("[\\p{Cntrl}\\p{Cf}\\u2028\\u2029]", "").strip();
        return clean.codePointCount(0, clean.length()) > longest ? clean.substring(0, clean.offsetByCodePoints(0, longest)) : clean;
    }

    private void use(Guest g, String key) {
        State.Key used = state.keys.remove(Secrets.hash(key));
        int group = used == null ? 0 : used.group;
        if (used == null || state.group(group) == null) {
            throw new No("This privilege key does not exist or was used already.");
        }
        state.members.get(g.member).groups.put(group, 0L);
        unsaved = changed = true;
        hears(g);
        tell(g, "event", "tone", "good", "text", "You are now in the group \"" + state.group(group).name + "\".");
        log("group", g, state.members.get(g.member), "Used a privilege key for the group " + state.group(group).name);
    }

    // ---- what people do

    /** @param m with "who", or the number itself */
    private Guest guest(JsonNode m) {
        Guest g = here.get(m.isObject() ? m.path("who").asInt(0) : m.asInt(0));
        if (g == null) {
            throw new No("This person is not here any more.");
        }
        return g;
    }

    private State.Channel channel(JsonNode m, String field) {
        State.Channel c = state.channel(m.path(field).asInt(0));
        if (c == null) {
            throw new No("This channel does not exist any more.");
        }
        return c;
    }

    private List<Guest> in(int channel) {
        return here.values().stream().filter(g -> g.channel == channel).toList();
    }

    private void act(Guest g, String kind, JsonNode m) {
        g.active = kind.equals("udp") || kind.equals("inspect") ? g.active : System.nanoTime();
        switch (kind) {
            case "status" -> {
                g.muted = m.path("muted").asBoolean(false);
                g.deaf = m.path("deaf").asBoolean(false);
                g.away = m.path("away").asBoolean(false) ? line(m.path("awayText").asString(""), 80) : null;
                hears(g);
                changed = true;
            }
            case "name" -> {
                String old = g.name;
                g.name = free(m.path("name").asString(""), g);
                state.members.get(g.member).name = g.name;
                unsaved = changed = true;
                event(here.values(), "normal", "\"" + old + "\" is now called \"" + g.name + "\"");
            }
            case "chat" -> chat(g, m);
            case "mail" -> mail(g, m);
            case "history" -> history(g, m);
            case "clear" -> clear(g, m);
            case "find" -> find(g, m);
            case "info" -> info(g, m);
            case "report" -> {
                need(g, "member.report");
                String text = line(m.path("text").asString(""), 300);
                State.Member other = member(m);
                if (text.isEmpty() || other.id.equals(g.member)) {
                    throw new No("Write what happened.");
                }
                if (++g.reports > 5) {
                    throw new No("You reported too much at once. Wait a minute.");
                }
                log("report", g, other, text);
                heard("report", other, "by", g.name, "text", text);
                event(here.values().stream().filter(x -> has(x, "member.reports")).toList(), "bad", "\"" + g.name + "\" reports \"" + other.name + "\": " + text);
                tell(g, "event", "tone", "good", "text", "Your report was sent to those who look after this server.");
            }
            case "warn" -> {
                need(g, "member.warn");
                State.Member other = member(m);
                above(g, other);
                warn(g, other, line(m.path("text").asString(""), 300));
                tell(g, "event", "tone", "good", "text", "\"" + other.name + "\" was warned.");
            }
            case "upload" -> upload(g, m);
            case "sound" -> sound(g, m);
            case "soundStop" -> in(g.channel).forEach(x -> tell(x, "soundStop", "from", g.id));
            case "soundEdit", "soundDelete" -> {
                need(g, "sounds.edit");
                Sounds.Sound s = sound(m);
                String name = line(m.path("name").asString(""), 60);
                if (kind.equals("soundEdit") && name.isEmpty()) {
                    throw new No("A sound needs a name.");
                }
                log("server", g, null, kind.equals("soundEdit") ? "Renamed the sound " + s.name() + " to " + name : "Deleted the sound " + s.name());
                clock.execute(() -> {
                    if (kind.equals("soundEdit")) {
                        sounds.rename(s.id(), name);
                    } else {
                        sounds.delete(s.id());
                    }
                    tellSounds();
                });
            }
            case "poke" -> {
                need(g, "chat.poke");
                disturb(g, state.members.get(guest(m).member), "quiet.poke");
                g.wrote.add(guest(m).member);
                tell(guest(m), "poke", "from", g.id, "name", g.name, "text", line(m.path("text").asString(""), 100));
            }
            case "about" -> {
                Guest other = guest(m);
                if (!other.member.equals(g.member)) {
                    need(g, "member.describe");
                    above(g, state.members.get(other.member));
                }
                state.members.get(other.member).about = line(m.path("text").asString(""), 200);
                unsaved = changed = true;
            }
            case "avatarDelete" -> {
                Guest other = guest(m);
                if (!other.member.equals(g.member)) {
                    need(g, "member.avatar");
                    above(g, state.members.get(other.member));
                }
                avatar(state.members.get(other.member), "");
            }
            case "ask" -> {
                g.asks = m.path("on").asBoolean(false) && !g.speaks && !g.talk;
                changed = true;
                if (g.asks) {
                    event(in(g.channel).stream().filter(x -> x != g && has(x, "voice.talkpower", state.channel(g.channel))).toList(), "normal", "\"" + g.name + "\" would like to talk");
                }
            }
            case "talk" -> {
                Guest other = guest(m);
                need(g, "voice.talkpower", state.channel(other.channel));
                other.talk = m.path("on").asBoolean(false);
                other.asks = false;
                hears(other);
                changed = true;
                event(List.of(other), "normal", other.talk ? "\"" + g.name + "\" lets you talk" : "\"" + g.name + "\" took your talk power");
            }
            case "channelKick" -> {
                Guest other = guest(m);
                need(g, "member.kick.channel", state.channel(other.channel));
                above(g, state.members.get(other.member));
                if (other.channel == state.main().id) {
                    throw new No("They are in the default channel already.");
                }
                go(other, state.main(), g);
                String why = line(m.path("reason").asString(""), 80);
                event(List.of(other), "bad", "You were kicked from the channel by \"" + g.name + "\"" + (why.isEmpty() ? "" : ": " + why));
            }
            case "channelOwner" -> {
                State.Channel c = channel(m, "channel");
                need(g, "channel.edit", c);
                Guest other = guest(m);
                c.owner = other.member;
                here.values().forEach(this::hears);
                unsaved = changed = true;
                event(List.of(other), "good", "The channel \"" + c.name + "\" is yours now. \"" + g.name + "\" gave it to you.");
            }
            case "banner" -> {
                need(g, "server.edit");
                if (m.path("delete").asBoolean(false)) {
                    banner("");
                } else {
                    String link = line(m.path("link").asString(""), 200);
                    if (!link.isEmpty() && !link.matches("https?://[^\\s\"<>]+")) {
                        throw new No("The link has to start with https:// or http://.");
                    }
                    state.server.bannerLink = link;
                    unsaved = changed = true;
                }
            }
            case "channelPlace" -> place(g, m);
            case "udp" -> {
                if (g.udp != null) {
                    g.udp.hears = false;
                }
            }
            case "join" -> {
                State.Channel c = channel(m, "channel");
                spoken(c);
                if (!c.main) {
                    need(g, "channel.join", c);
                }
                String word = m.path("password").asString("");
                if (!c.password.isEmpty() && (!has(g, "channel.join.locked", c) || !c.salt.isEmpty() && !word.isEmpty())) {
                    boolean good = right(g, c.password.equals(g.knows));
                    if (!c.salt.isEmpty()) {
                        tell(g, "unlocked", "channel", c.id, "good", good);
                        g.unlocked = good ? c.salt : g.unlocked;
                    }
                    if (!good) {
                        if (!c.salt.isEmpty()) {
                            return; // they know it already
                        }
                        throw new No("The password of the channel is wrong.");
                    }
                }
                if (c.limit > 0 && in(c.id).size() >= c.limit && !has(g, "channel.join.full", c)) {
                    throw new No("The channel is full.");
                }
                go(g, c, null);
            }
            case "unlock" -> { // they are in it already
                State.Channel c = channel(m, "channel");
                boolean good = right(g, !c.salt.isEmpty() && c.password.equals(g.knows));
                g.unlocked = good ? c.salt : g.unlocked;
                changed = true;
                tell(g, "unlocked", "channel", c.id, "good", good);
            }
            case "move" -> {
                Guest other = guest(m);
                need(g, "member.move", state.channel(other.channel));
                above(g, state.members.get(other.member));
                State.Channel to = channel(m, "channel");
                spoken(to);
                go(other, to, g);
            }
            case "channel" -> channelEdit(g, m);
            case "channelDelete" -> channelDelete(g, m);
            case "kick" -> {
                Guest other = guest(m);
                need(g, "member.kick.server");
                above(g, state.members.get(other.member));
                String why = line(m.path("reason").asString(""), 80);
                log("kick", g, state.members.get(other.member), why);
                heard("kick", state.members.get(other.member), "by", g.name, "text", why);
                remove(other, "was kicked by \"" + g.name + "\"" + (why.isEmpty() ? "" : " (" + why + ")"), "You were kicked from the server" + (why.isEmpty() ? "." : ": " + why));
            }
            case "ban" -> {
                need(g, "member.ban");
                State.Member other = member(m); // also somebody who is not here
                above(g, other);
                if (other.id.equals(g.member)) {
                    throw new No("You cannot ban yourself.");
                }
                state.bans.removeIf(b -> b.member.equals(other.id));
                State.Ban b = new State.Ban();
                b.id = state.server.next++;
                b.member = other.id;
                b.teamSpeak = other.confirmed ? other.teamSpeak : ""; // else they could have named somebody else's, who would be banned with them
                b.name = other.name;
                b.reason = line(m.path("reason").asString(""), 80);
                int minutes = Math.max(0, m.path("minutes").asInt(0));
                b.until = minutes == 0 ? 0 : System.currentTimeMillis() + minutes * 60_000L;
                state.bans.add(b);
                shelf.drop(other.id);
                log("ban", g, other, (minutes == 0 ? "For ever" : "For " + minutes + " minutes") + (b.reason.isEmpty() ? "" : ": " + b.reason));
                unsaved = changed = true;
                heard("ban", other, "by", g.name, "text", b.reason);
                Guest now = present(other.id);
                if (now != null) {
                    remove(now, "was banned by \"" + g.name + "\"", "You were banned from this server" + (b.reason.isEmpty() ? "." : ": " + b.reason));
                }
            }
            case "say" -> {
                String text = words(m.path("text").asString(""), TEXT);
                String to = m.path("to").asString("channel");
                if (text.isEmpty()) {
                    return;
                }
                switch (to) {
                    case "server" -> {
                        need(g, "chat.server");
                        here.values().forEach(x -> tell(x, "say", "to", to, "name", g.name, "text", text));
                    }
                    case "channel" -> {
                        State.Channel c = channel(m, "channel");
                        need(g, "chat.channel", c);
                        if (c.text) {
                            post(c, null, g.name, text, null);
                        } else {
                            in(c.id).forEach(x -> tell(x, "say", "to", to, "name", g.name, "text", text));
                        }
                    }
                    default -> {
                        need(g, "chat.private");
                        event(List.of(guest(m)), "normal", g.name + ": " + text);
                    }
                }
            }
            case "rule" -> rule(g, m.has("rule") ? rule(g, m) : null, m);
            case "ruleOn" -> {
                State.Rule r = rule(g, m);
                boolean on = m.path("on").asBoolean(false);
                if (on && !r.author.equals(g.member)) {
                    throw new No("Only its author can switch it on. Save it yourself to become its author.");
                }
                r.on = on;
                unsaved = true;
                log("rule", g, null, (r.on ? "Switched on " : "Switched off ") + r.name);
                heard("rules", null);
            }
            case "line" -> tell(g, "line", "word", lines.word(g));
            case "bots" -> {
                need(g, "bot.edit");
                tell(g, "bots", "bots", state.members.values().stream().filter(x -> !x.token.isEmpty())
                        .map(x -> Map.of("member", x.id, "name", x.name, "seen", x.seen, "first", x.first, "groups", x.groups.keySet())).toList());
            }
            case "bot" -> {
                need(g, "bot.edit");
                String name = line(m.path("name").asString(""), 30);
                if (name.isEmpty() || state.members.values().stream().anyMatch(x -> x.name.equalsIgnoreCase(name))) {
                    throw new No("A bot needs a name of its own.");
                }
                if (state.members.values().stream().filter(x -> !x.token.isEmpty()).count() >= 100) {
                    throw new No("There are too many bots.");
                }
                State.Member x = state.member("bot-" + Secrets.text(Secrets.random(18)));
                x.name = name;
                x.about = "A bot";
                x.first = System.currentTimeMillis();
                token(g, x);
                log("bot", g, x, "Made the bot");
            }
            case "botToken" -> {
                State.Member x = bot(g, m);
                token(g, x);
                log("bot", g, x, "Gave the bot a new token");
            }
            case "botDelete" -> {
                State.Member x = bot(g, m);
                state.members.remove(x.id);
                unsaved = true;
                heard("bot", null);
                log("bot", g, x, "Deleted the bot");
            }
            case "ruleDelete" -> {
                State.Rule r = rule(g, m);
                state.rules.remove(r);
                unsaved = true;
                log("rule", g, null, "Deleted " + r.name);
                heard("rules", null);
            }
            case "unban" -> {
                need(g, "member.ban");
                String who = m.path("member").asString("");
                if (state.bans.removeIf(b -> b.member.equals(who))) {
                    log("unban", g, state.members.get(who), "");
                    unsaved = changed = true;
                }
            }
            case "group" -> group(g, m);
            case "channelGroup" -> channelGroup(g, m);
            case "groupEdit" -> groupEdit(g, m);
            case "groupIconDelete" -> {
                need(g, "group.edit");
                icon(edited(g, m), "");
            }
            case "channelIconDelete" -> {
                need(g, "channel.edit", channel(m, "channel"));
                icon(channel(m, "channel"), "");
            }
            case "groupNode" -> {
                need(g, "group.edit");
                State.Group group = edited(g, m);
                Permissions.Grant grant = grant(g, m);
                if (group == state.top() && grant.node().equals("*")) {
                    throw new No("The highest group keeps all permissions, otherwise nobody could give any.");
                }
                log("permission", g, null, group.name + ": " + grant + (m.path("on").asBoolean(false) ? "" : " taken away"));
                set(m, grant, x -> group.nodes.remove(x), x -> group.nodes.add(x), group.nodes.size());
            }
            case "memberNode" -> {
                need(g, "group.edit");
                State.Member other = member(m);
                manage(g, other);
                long until = until(m);
                Permissions.Grant grant = grant(g, m);
                log("permission", g, other, grant + (m.path("on").asBoolean(false) ? "" : " taken away"));
                set(m, grant, x -> other.nodes.remove(x), x -> other.nodes.put(x, until), other.nodes.size());
            }
            case "inspect" -> {
                looks(g);
                inspect(g, m);
            }
            case "members" -> {
                looks(g);
                members(g, m.path("search").asString("").toLowerCase(java.util.Locale.ROOT));
            }
            case "groupDelete" -> {
                need(g, "group.edit");
                State.Group group = edited(g, m);
                if (group == state.top() || group.everybody) {
                    throw new No("This group is needed.");
                }
                log("permission", g, null, "Deleted the group " + group.name);
                icon(group, "");
                state.groups.remove(group);
                state.groups.stream().filter(x -> x.parent == group.id).forEach(x -> x.parent = group.parent);
                state.members.values().forEach(x -> {
                    x.groups.remove(group.id);
                    x.rooms.values().removeIf(id -> id == group.id);
                });
                state.expected.values().forEach(x -> {
                    x.groups.remove(group.id);
                    x.rooms.values().removeIf(id -> id == group.id);
                });
                state.keys.values().removeIf(x -> x.group == group.id);
                granted();
            }
            case "key" -> use(g, m.path("key").asString("").strip());
            case "keyMake" -> {
                State.Group group = given(g, m);
                if (state.keys.size() > 200) {
                    throw new No("There are too many unused privilege keys.");
                }
                String key = Secrets.text(Secrets.random(18));
                state.keys.put(Secrets.hash(key), new State.Key(Secrets.hash(key), group.id));
                unsaved = true;
                tell(g, "event", "tone", "good", "text", "Privilege key for the group \"" + group.name + "\", works once: " + key);
            }
            case "confirm" -> {
                need(g, "member.confirm");
                Guest other = guest(m);
                boolean yes = m.path("on").asBoolean(false) && !other.teamSpeak.isEmpty();
                if (yes) {
                    welcomeBack(g, other);
                }
                state.members.get(other.member).confirmed = yes;
                unsaved = changed = true;
            }
            case "release" -> { // the identity was taken by the wrong one
                need(g, "member.confirm");
                Guest other = guest(m);
                above(g, state.members.get(other.member));
                State.Member x = state.members.get(other.member);
                x.teamSpeak = other.teamSpeak = "";
                x.confirmed = false;
                unsaved = changed = true;
            }
            case "server" -> {
                need(g, "server.edit");
                String name = line(m.path("name").asString(state.server.name), 60);
                state.server.name = name.isEmpty() ? state.server.name : name;
                state.server.welcome = line(m.path("welcome").asString(state.server.welcome), 500);
                if (ServerSettings.CODECS.contains(m.path("codec").asString(""))) {
                    state.server.codec = m.path("codec").asString("");
                }
                if (m.has("password")) {
                    String word = m.path("password").asString("");
                    state.server.password = word.isEmpty() ? "" : made(g).stored;
                }
                log("server", g, null, "Changed the server" + (m.has("password") ? " and its password" : ""));
                unsaved = changed = true;
            }
            case "tunnel" -> {
                need(g, "server.tunnel");
                if (tunnel == null) {
                    throw new No(settings.tunnel() ? "This server gets its TLS from a proxy, so it can have no tunnel." : "The operator of this server does not allow a tunnel.");
                }
                boolean on = m.path("on").asBoolean(false);
                boolean fresh = m.path("new").asBoolean(false);
                log("server", g, null, !on ? "Closed the tunnel" : fresh ? "Made a new link for the tunnel" : "Opened the tunnel");
                tell(g, "event", "tone", "normal", "text", on ? "Opening the tunnel..." : "Closing the tunnel...");
                tunnel(g, on, fresh);
            }
            case "slots" -> {
                need(g, "server.slots");
                state.server.slots = Math.clamp(m.path("slots").asInt(0), 0, 10_000);
                log("server", g, null, "Slots: " + (state.server.slots == 0 ? "no limit" : state.server.slots));
                unsaved = changed = true;
            }
            default -> LOG.debug("Unknown message");
        }
    }

    private static void spoken(State.Channel c) {
        spoken(c.text, "\"" + c.name + "\" is only for writing. Nobody can go into it.");
    }

    private static void spoken(boolean not, String why) {
        if (not) {
            throw new No(why);
        }
    }

    private final Posts posts;
    private long postNumber;

    /** Into a text channel: for everybody who may read it, wherever they are. The writer gets it too, and sees that it arrived. */
    private void post(State.Channel c, Guest from, String name, String text, Shelf.Item file) {
        State.Post p = new State.Post();
        p.id = postNumber = Math.max(postNumber + 1, System.currentTimeMillis());
        p.channel = c.id;
        p.time = System.currentTimeMillis();
        p.member = from == null ? "" : from.member;
        p.name = name;
        p.text = text;
        if (file != null) {
            p.file = file.id();
            p.fileName = file.name();
            p.fileSize = file.size();
        }
        posts.add(p, () -> {
            synchronized (this) {
                if (from != null) {
                    tell(from, "event", "tone", "bad", "text", "Your message in \"" + c.name + "\" could not be kept. Those who were here have read it.");
                }
            }
        });
        Map<String, Object> shown = shown(p);
        here.values().stream().filter(x -> has(x, "channel.join", c)).forEach(x -> tell(x, "post", "channel", c.id, "message", shown));
    }

    private Map<String, Object> shown(State.Post p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("number", p.id);
        m.put("time", p.time);
        m.put("member", p.member);
        m.put("name", p.name);
        m.put("text", p.text);
        if (!p.file.isEmpty()) {
            m.put("file", Map.of("id", shelf.item(p.file) == null ? "" : p.file, "name", p.fileName, "size", p.fileSize)); // without an ID it is not here any more
        }
        return m;
    }

    private void history(Guest g, JsonNode m) {
        State.Channel c = channel(m, "channel");
        need(g, "channel.join", c);
        long before = m.path("before").asLong(0);
        posts.read(c.id, before, found -> {
            synchronized (this) {
                if (here.get(g.id) == g && has(g, "channel.join", c)) {
                    List<Map<String, Object>> page = found.stream().limit(Posts.PAGE).map(this::shown).toList();
                    tell(g, "history", "channel", c.id, "before", before, "more", found.size() > Posts.PAGE, "messages", page.reversed());
                }
            }
        }, () -> {
            synchronized (this) {
                tell(g, "history", "channel", c.id, "before", before, "problem", "The log cannot be read at the moment.");
            }
        });
    }

    private void clear(Guest g, JsonNode m) {
        State.Channel c = channel(m, "channel");
        need(g, "channel.clear", c);
        posts.clear(c.id, () -> {
            synchronized (this) {
                log("channel", g, null, "Cleared the log of " + c.name);
                here.values().stream().filter(x -> has(x, "channel.join", c)).forEach(x -> tell(x, "cleared", "channel", c.id, "by", g.name));
            }
        }, () -> {
            synchronized (this) {
                tell(g, "event", "tone", "bad", "text", "The log of \"" + c.name + "\" could not be cleared.");
            }
        });
    }

    /** Private messages come sealed: this server passes them on and cannot read them. */
    private void chat(Guest g, JsonNode m) {
        String to = m.path("to").asString("channel");
        if (to.equals("person")) {
            need(g, "chat.private");
            Guest other = guest(m);
            disturb(g, state.members.get(other.member), "quiet.chat");
            g.wrote.add(other.member);
            tell(other, "chat", "to", to, "from", g.id, "name", g.name, "sealed", sealed(m));
            state.members.get(g.member).messages++;
            metric.messages++;
            unsaved = true;
            return;
        }
        State.Channel secret = to.equals("channel") ? state.channel(g.channel) : null;
        if (secret != null && !secret.salt.isEmpty() && m.has("sealed")) {
            need(g, "chat.channel", secret);
            String sealed = sealed(m);
            in(g.channel).stream().filter(x -> x != g).forEach(x -> tell(x, "chat", "to", to, "from", g.id, "name", g.name, "sealed", sealed));
            state.members.get(g.member).messages++;
            metric.messages++;
            unsaved = true;
            return;
        }
        String text = words(m.path("text").asString(""), 1_000_000);
        Shelf.Item file = shelf.item(m.path("file").asString(""));
        if (file != null && !file.owner().equals(g.member)) {
            file = null;
        }
        if (text.isEmpty() && file == null) {
            return;
        }
        if (text.codePointCount(0, text.length()) > TEXT) {
            throw new No("The message is too long.");
        }
        State.Channel c = to.equals("server") ? null : to.equals("text") ? channel(m, "channel") : state.channel(g.channel);
        need(g, to.equals("server") ? "chat.server" : "chat.channel", c);
        if (to.equals("text")) {
            need(g, "channel.join", c);
            spoken(!c.text, "This is not a text channel any more.");
        }
        if (to.equals("channel") && c != null && !c.salt.isEmpty()) {
            throw new No("This channel is encrypted. Your message was not, so it was not passed on.");
        }
        Collection<Guest> all = to.equals("server") ? here.values() : in(g.channel);
        if (to.equals("text")) {
            heard("chat", state.members.get(g.member), "to", to, "text", text, "channel", c.id, "channelName", c.name);
        } else {
            heard("chat", state.members.get(g.member), "to", to, "text", text);
        }
        state.members.get(g.member).messages++;
        metric.messages++;
        metric.files += file == null ? 0 : 1;
        unsaved = true;
        if (to.equals("text")) {
            post(c, g, g.name, text, file);
            return;
        }
        for (Guest other : all) {
            if (other != g) {
                if (file == null) {
                    tell(other, "chat", "to", to, "from", g.id, "name", g.name, "text", text);
                } else {
                    tell(other, "chat", "to", to, "from", g.id, "name", g.name, "text", text, "file", Map.of("id", file.id(), "name", file.name(), "size", file.size()));
                }
            }
        }
    }

    /** Text with several lines. */
    private static String words(String text, int longest) {
        String clean = text.replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "").strip();
        return clean.length() > longest ? clean.substring(0, longest) : clean;
    }

    private static String sealed(JsonNode m) {
        String s = m.path("sealed").asString("");
        if (!s.matches("[A-Za-z0-9_-]{100," + SEALED + "}")) {
            throw new No("The message is too long, or was not encrypted.");
        }
        return s;
    }

    /** The keys of somebody who may not be here, to write to them. */
    private void find(Guest g, JsonNode m) {
        need(g, "chat.offline");
        String name = m.path("name").asString("").strip();
        State.Member to = m.has("member") ? member(m) : state.members.values().stream().filter(x -> x.name.equalsIgnoreCase(name))
                .max(java.util.Comparator.comparingLong(x -> x.seen)).orElseThrow(() -> new No("This server does not know \"" + line(name, 30) + "\"."));
        tell(g, "found", "number", m.path("number").asInt(0), "member", to.id, "name", to.name, "key", to.key, "box", to.box);
    }

    /** For somebody who is not here: they get it when they come. */
    private void mail(Guest g, JsonNode m) {
        need(g, "chat.offline");
        String text = sealed(m);
        State.Member to = member(m);
        disturb(g, to, "quiet.chat");
        if (state.mails.stream().filter(x -> x.receiver.equals(to.id)).count() >= 100 || state.mails.stream().filter(x -> x.sender.equals(g.member)).count() >= 50) {
            throw new No("Too many messages are waiting already.");
        }
        State.Member me = state.members.get(g.member);
        Guest now = here.values().stream().filter(x -> x.member.equals(to.id)).findFirst().orElse(null);
        me.messages++;
        metric.messages++;
        if (now != null) {
            tell(now, "mail", "member", me.id, "name", me.name, "key", me.key, "box", me.box, "sealed", text, "time", System.currentTimeMillis());
        } else {
            post(me, to, text);
        }
        tell(g, "event", "tone", "good", "text", "\"" + to.name + "\" " + (now != null ? "is here and got your message." : "gets your message when they come."));
    }

    private void post(State.Member from, State.Member to, String text) {
        State.Mail x = new State.Mail();
        x.id = state.server.next++;
        x.sender = from == null ? "" : from.id; // empty: the text is from the server itself, and not sealed
        x.name = from == null ? state.server.name : from.name;
        x.receiver = to.id;
        x.text = text;
        x.time = System.currentTimeMillis();
        state.mails.add(x);
        unsaved = true;
    }

    /** @param by null for the server itself */
    private void warn(Guest by, State.Member other, String text) {
        log("warning", by, other, text);
        heard("warning", other, "by", by == null ? state.server.name : by.name, "text", text);
        String name = by == null ? state.server.name : by.name;
        List<Guest> now = here.values().stream().filter(x -> x.member.equals(other.id)).toList();
        now.forEach(x -> tell(x, "warned", "name", name, "text", text));
        if (now.isEmpty()) {
            post(null, other, "You were warned by \"" + name + "\"" + (text.isEmpty() ? "." : ": " + text));
        }
    }

    /** What TeamSpeak shows as the connection info of a client. */
    private void info(Guest g, JsonNode m) {
        Guest o = guest(m);
        State.Member x = state.members.get(o.member);
        long now = System.currentTimeMillis();
        List<Object> all = new ArrayList<>(List.of("id", o.id, "member", x.id, "name", o.name, "client", o.client, "platform", o.platform, "ping", o.ping,
                "udp", o.udp != null && o.udp.hears, "idle", (System.nanoTime() - o.active) / 1_000_000_000L, "online", (now - o.connected) / 1000));
        all.addAll(List.of("first", x.first, "visits", x.visits, "allOnline", x.online + (now - o.connected) / 1000, "voice", x.voice, "messages", x.messages));
        if (o == g || has(g, "server.address")) {
            all.addAll(List.of("address", o.ip));
        }
        tell(g, "info", all.toArray());
    }

    private Object[] sounds() {
        return new Object[] {"most", sounds.most(), "seconds", sounds.longest(), "sounds", sounds.all().stream().map(s -> {
            State.Member by = state.members.get(s.member());
            return Map.of("id", s.id(), "name", s.name(), "milliseconds", s.milliseconds(), "by", by == null ? "" : by.name);
        }).toList()};
    }

    private synchronized void tellSounds() {
        Object[] all = sounds();
        here.values().forEach(g -> tell(g, "sounds", all));
        heard("sounds", null);
    }

    private Sounds.Sound sound(JsonNode m) {
        Sounds.Sound s = sounds.get(m.path("id").asString(""));
        if (s == null) {
            throw new No("This sound is not here any more.");
        }
        return s;
    }

    /** Everybody in the channel plays it themselves, so nothing is lost on the way. */
    private void sound(Guest g, JsonNode m) {
        State.Channel c = g.id == 0 ? channel(m, "channel") : state.channel(g.channel);
        need(g, "sounds.play", c);
        if (g.id != 0 && c != null && c.moderated && !talks(g, c)) {
            throw new No("This channel is moderated. Whoever cannot talk here cannot play sounds either.");
        }
        Sounds.Sound s = sound(m);
        in(c.id).stream().filter(x -> !x.deaf).forEach(x -> tell(x, "sound", "id", s.id(), "from", g.id, "name", s.name(), "by", g.name));
    }

    /** Gives a ticket; the file itself comes over HTTP, see {@link Shelf}. */
    private void upload(Guest g, JsonNode m) {
        int number = m.path("number").asInt(0);
        boolean avatar = m.path("avatar").asBoolean(false);
        boolean banner = m.path("banner").asBoolean(false);
        int icon = m.path("icon").asInt(0);
        int room = m.path("room").asInt(0); // the icon of a channel
        boolean sound = m.path("sound").asBoolean(false);
        try {
            if (icon != 0) {
                need(g, "group.edit");
                edited(g, json.createObjectNode().put("group", icon));
            } else if (room != 0) {
                need(g, "channel.edit", channel(m, "room"));
            } else if (!avatar) {
                need(g, banner ? "server.edit" : sound ? "sounds.edit" : "files.send");
            }
            if (sound && sounds.all().size() >= sounds.most()) {
                throw new No(sounds.most() == 0 ? "This server has no soundboard." : "The soundboard is full. Delete a sound first.");
            }
            long size = m.path("size").asLong(0);
            String name = m.path("name").asString("");
            String title = line(name, 60).isEmpty() ? "Sound" : line(name, 60);
            java.util.function.Consumer<String> done = id -> {
                synchronized (this) {
                    if (sound) {
                        log("server", g, null, "Added the sound " + title);
                        tellSounds();
                    } else if (avatar) {
                        avatar(state.members.get(g.member), id);
                    } else if (banner) {
                        banner(id);
                    } else if (icon != 0) {
                        icon(state.group(icon), id);
                    } else if (room != 0) {
                        icon(state.channel(room), id);
                    }
                    Shelf.Item i = shelf.item(id);
                    tell(g, "uploaded", "number", number, "id", id, "name", i == null ? "" : i.name(), "size", i == null ? 0 : i.size());
                }
            };
            String word = sound ? shelf.ticket(g.member, "", size, (long) sounds.longest() * 50 * Sounds.FRAME, sounds.keep(title, g.member), done)
                    : avatar || banner || icon != 0 || room != 0 ? shelf.picture(g.member, size, done) : shelf.file(g.member, name, size, done);
            tell(g, "upload", "number", number, "word", word);
        } catch (No | Shelf.Full e) {
            tell(g, "upload", "number", number, "problem", e.getMessage());
        }
    }

    private void avatar(State.Member of, String id) {
        String old = of.avatar;
        of.avatar = id;
        forget(old);
    }

    private void banner(String id) {
        String old = state.server.banner;
        state.server.banner = id;
        forget(old);
    }

    private void icon(State.Group group, String id) {
        String old = group == null ? id : group.icon; // it may be gone in the meantime
        if (group != null) {
            group.icon = id;
        }
        forget(old);
    }

    private void icon(State.Channel c, String id) {
        String old = c == null ? id : c.icon;
        if (c != null) {
            c.icon = id;
        }
        forget(old);
    }

    private void forget(String old) {
        unsaved = changed = true;
        clock.execute(() -> shelf.dropAvatar(old)); // the database may take its time
    }

    private void go(Guest who, State.Channel to, Guest by) {
        if (who.channel == to.id) {
            return;
        }
        int from = who.channel;
        into(who, to);
        heard("switch", state.members.get(who.member), "from", from, "by", by == null ? "" : by.name);
        List<Guest> all = here.values().stream().filter(x -> x == who || sees(x, to.id)).toList();
        event(all, "normal", "\"" + who.name + "\" " + (by == null ? "switched to" : "was moved by \"" + by.name + "\" to") + " channel \"" + to.name + "\"");
        event(here.values().stream().filter(x -> !all.contains(x) && sees(x, from)).toList(), "normal", "\"" + who.name + "\" went to a channel that you cannot look into");
        sweep();
    }

    private void into(Guest who, State.Channel to) {
        who.channel = to.id;
        who.talk = who.asks = false;
        hears(who);
        changed = true;
    }

    /** Temporary channels go when nobody is in them or below them. */
    private void sweep() {
        while (true) {
            List<State.Channel> empty = state.channels.stream().filter(c -> c.temporary && !c.main && in(c.id).isEmpty() && state.channels.stream().noneMatch(x -> x.parent == c.id)).toList();
            if (empty.isEmpty()) {
                return;
            }
            state.channels.removeAll(empty);
            gone(empty);
            empty.forEach(c -> clock.execute(() -> boards.delete(c.id)));
            unsaved = changed = true;
        }
    }

    /** Puts a channel directly after another one, or first below its parent. */
    private void place(Guest g, JsonNode m) {
        State.Channel c = channel(m, "channel");
        need(g, "channel.edit");
        int after = m.path("after").asInt(0);
        int parent = after == 0 ? m.path("parent").asInt(0) : channel(m, "after").parent;
        if (after == c.id) {
            return;
        }
        possible(c, parent, c.name);
        order(c, parent, after);
        unsaved = changed = true;
    }

    /** Right after another one, or as the first. */
    private void order(State.Channel c, int parent, int after) {
        List<State.Channel> all = new ArrayList<>(state.channels.stream().filter(x -> x != c && x.parent == parent).toList());
        int at = 0;
        for (int i = 0; i < all.size(); i++) {
            at = all.get(i).id == after ? i + 1 : at;
        }
        all.add(at, c);
        c.parent = parent;
        for (int i = 0; i < all.size(); i++) {
            all.get(i).place = i;
        }
        state.sort();
    }

    private void possible(State.Channel c, int parent, String name) {
        int depth = 0;
        for (int p = parent; p != 0; p = state.channel(p).parent) {
            if (state.channel(p) == null || p == c.id || ++depth > 8) {
                throw new No("The channel cannot be there.");
            }
        }
        if (state.channels.stream().anyMatch(o -> o != c && o.parent == parent && o.name.equalsIgnoreCase(name))) {
            throw new No("There is a channel with this name already.");
        }
    }

    private void channelEdit(Guest g, JsonNode m) {
        boolean fresh = !m.has("channel");
        State.Channel c = fresh ? new State.Channel() : channel(m, "channel");
        boolean lasting = has(g, "channel.create.permanent", state.channel(m.path("parent").asInt(c.parent))); // else only temporary ones
        if (!fresh) {
            need(g, "channel.edit", c);
        } else if (!lasting) {
            need(g, "channel.create.temporary", state.channel(m.path("parent").asInt(0)));
        }
        Guest with = fresh && m.has("with") ? guest(m.path("with")) : g.id == 0 ? null : g; // who goes into a temporary one, and owns it
        if (with != null && with != g) {
            need(g, "member.move", state.channel(with.channel));
            above(g, state.members.get(with.member));
        }
        if (fresh && with == null && (m.path("temporary").asBoolean(false) || !lasting)) {
            throw new No("A temporary channel needs somebody who goes into it.");
        }
        if (!lasting && m.path("text").asBoolean(false) && !c.text) {
            throw new No("A text channel is a lasting one, and you may only create temporary channels.");
        }
        String name = line(m.path("name").asString(c.name), 40);
        if (name.isEmpty()) {
            throw new No("A channel needs a name.");
        }
        int parent = m.path("parent").asInt(c.parent);
        if (!fresh && parent != c.parent) {
            need(g, "channel.edit");
        }
        possible(c, parent, name);
        int mine = state.rank(state.members.get(g.member));
        RANKS.forEach((field, r) -> {
            int before = r.get().applyAsInt(c);
            int now = m.path(field).asInt(before);
            if (now != before && (now < 0 || Math.max(now, before) > mine)) {
                throw new No("You can only ask for ranks up to your own, " + mine + (before > mine ? ", and not change the higher one that this channel has." : "."));
            }
        });
        if (fresh) {
            if (state.channels.size() >= CHANNELS) {
                throw new No("There are too many channels.");
            }
            c.id = state.server.next++;
            c.owner = with == null ? g.member : with.member;
            c.place = state.channels.stream().filter(x -> x.parent == parent).mapToInt(x -> x.place + 1).max().orElse(0);
            state.channels.add(c);
        }
        c.name = name;
        c.parent = parent;
        if (m.has("after") && lasting) {
            order(c, parent, m.path("after").asInt(0));
        }
        c.topic = line(m.path("topic").asString(c.topic), 200);
        c.limit = Math.max(0, m.path("limit").asInt(c.limit));
        if (has(g, "channel.description", c)) { // else they would delete what they cannot read
            c.description = words(m.path("description").asString(c.description), State.DESCRIPTION);
        }
        boolean talk = m.path("rankTalk").asInt(c.talkRank) != c.talkRank;
        RANKS.forEach((field, r) -> r.set().accept(c, m.path(field).asInt(r.get().applyAsInt(c))));
        c.moderated = talk && c.talkRank > 0 || m.path("moderated").asBoolean(c.moderated);
        c.talkRank = c.moderated ? c.talkRank : 0;
        boolean text = m.path("text").asBoolean(c.text);
        boolean main = m.path("main").asBoolean(c.main);
        if (text && !c.text && (c.main || !in(c.id).isEmpty())) {
            throw new No(c.main ? "The default channel cannot be only for writing." : "There are still people in this channel.");
        }
        main &= !text;
        c.text = text;
        if (main && !c.main) {
            need(g, "channel.edit");
            state.channels.forEach(x -> x.main = false);
            c.main = true;
        }
        c.temporary = !c.main && !c.text && (m.path("temporary").asBoolean(c.temporary) || !lasting && (fresh || c.temporary));
        if (m.has("password")) {
            String word = m.path("password").asString("");
            c.password = word.isEmpty() ? "" : made(g).stored;
            c.salt = word.isEmpty() ? "" : g.made.salt;
            if (g.id != 0 && m.has("salt") && !word.isEmpty()) {
                g.unlocked = c.salt; // it is their own
            }
            clock.execute(() -> boards.delete(c.id)); // the board of an open channel does not become one of an encrypted one, nor the other way round
        }
        if (c.main || c.text) {
            c.lock("", ""); // everybody arrives here; who can read a text channel is a matter of permissions
        }
        if (c.text) {
            c.limit = 0;
            c.moderated = false;
            c.talkRank = 0;
        }
        state.sort();
        here.values().forEach(this::hears);
        if (fresh && c.temporary) {
            into(with, c);
        }
        sweep();
        unsaved = changed = true;
        log("channel", g, null, (fresh ? "Created " : "Changed ") + c.name);
        event(here.values(), "normal", "Channel \"" + c.name + "\" was " + (fresh ? "created" : "changed") + " by \"" + g.name + "\"");
    }

    /** What was only for these channels goes with them. */
    private void gone(List<State.Channel> channels) {
        Set<Integer> ids = channels.stream().map(c -> c.id).collect(java.util.stream.Collectors.toSet());
        java.util.function.Predicate<String> there = n -> {
            Permissions.Grant x = Permissions.parse(n);
            return x != null && ids.contains(x.channel());
        };
        state.groups.forEach(x -> x.nodes.removeIf(there));
        state.members.values().forEach(x -> {
            x.nodes.keySet().removeIf(there);
            x.rooms.keySet().removeAll(ids);
        });
        state.expected.values().forEach(x -> x.rooms.keySet().removeAll(ids));
        channels.stream().filter(c -> !c.icon.isEmpty()).forEach(c -> forget(c.icon));
    }

    private void channelDelete(Guest g, JsonNode m) {
        State.Channel c = channel(m, "channel");
        need(g, "channel.delete", c);
        Set<Integer> all = new TreeSet<>(Set.of(c.id));
        while (all.addAll(state.channels.stream().filter(x -> all.contains(x.parent)).map(x -> x.id).toList())) {
            // those below, and below them
        }
        State.Channel rest = state.main();
        if (all.contains(rest.id)) {
            throw new No("The default channel stays. Make another one the default first.");
        }
        here.values().stream().filter(x -> all.contains(x.channel)).forEach(x -> into(x, rest));
        List<State.Channel> old = state.channels.stream().filter(x -> all.contains(x.id)).toList();
        state.channels.removeAll(old);
        gone(old);
        all.forEach(x -> posts.clear(x, () -> { }, () -> { }));
        clock.execute(() -> all.forEach(boards::delete));
        unsaved = changed = true;
        log("channel", g, null, "Deleted " + c.name);
        event(here.values(), "normal", "Channel \"" + c.name + "\" was deleted by \"" + g.name + "\"");
    }

    private void remove(Guest other, String othersSee, String theySee) {
        tell(other, "bye", "text", theySee, "again", false);
        leave(other, othersSee);
        other.wire.close();
    }

    /** The group in the message, if this person may give it. */
    private State.Group given(Guest g, JsonNode m) {
        boolean chosen = has(g, "group.give." + m.path("group").asInt(0)); // somebody decided that they may give this one, whatever is in it
        if (!chosen) {
            need(g, "group.give");
        }
        State.Group group = edited(g, m);
        if (group.everybody) {
            throw new No("Everybody is in this group.");
        }
        if (group.channel) {
            throw new No("This group is only given in channels.");
        }
        if (!chosen) {
            state.brings(group).forEach(x -> holds(g, x));
        }
        return group;
    }

    /** The group in the message, if its rank is below this person's. */
    private State.Group edited(Guest g, JsonNode m) {
        State.Group group = state.group(m.path("group").asInt(0));
        if (group == null) {
            throw new No("This group does not exist any more.");
        }
        if (!over(g, group)) {
            throw new No("You can only manage groups below your own.");
        }
        return group;
    }

    /** Somebody here, or by their ID, also if they are not here. */
    private State.Member member(JsonNode m) {
        State.Member x = m.has("member") ? state.members.get(m.path("member").asString("")) : state.members.get(guest(m).member);
        if (x == null) {
            throw new No("This server does not know this person.");
        }
        return x;
    }

    private static long until(JsonNode m) {
        long minutes = Math.max(0, m.path("minutes").asLong(0));
        return minutes == 0 ? 0 : System.currentTimeMillis() + Math.min(minutes, 5_000_000) * 60_000;
    }

    private Permissions.Grant grant(Guest g, JsonNode m) {
        Permissions.Grant grant = Permissions.parse(m.path("node").asString("").strip().toLowerCase(java.util.Locale.ROOT));
        if (grant == null) {
            throw new No("This is no permission. It looks like member.kick.server, -chat.poke, channel.* or 12:voice.speak.");
        }
        if (grant.channel() != 0 && state.channel(grant.channel()) == null) {
            throw new No("There is no channel with the number " + grant.channel() + ".");
        }
        holds(g, grant);
        return grant;
    }

    /** Sets one permission: "allow", "deny" or neither. The other way round is taken away with it. */
    private void set(JsonNode m, Permissions.Grant grant, java.util.function.Consumer<String> remove, java.util.function.Consumer<String> add, int size) {
        remove.accept(new Permissions.Grant(grant.channel(), !grant.allow(), grant.node()).toString());
        remove.accept(grant.toString());
        if (m.path("on").asBoolean(false)) {
            if (size >= 1000) {
                throw new No("There are too many permissions.");
            }
            add.accept(grant.toString());
        }
        granted();
    }

    /** After every change of permissions. */
    private void granted() {
        here.values().forEach(this::hears);
        unsaved = changed = true;
    }

    private void looks(Guest g) {
        if (!has(g, "group.edit")) {
            need(g, "group.give");
        }
    }

    /** Every permission of a group or a member in one place: what is set there, what counts, and why. */
    private void inspect(Guest to, JsonNode m) {
        State.Group group = m.has("group") ? state.group(m.path("group").asInt(0)) : null;
        State.Member who = group == null ? member(m) : null;
        State.Channel c = state.channel(m.path("channel").asInt(0));
        int place = c == null ? 0 : c.id;
        List<Permissions.Level> levels = group == null ? state.levels(who) : state.levels(group);
        Map<String, Long> own = new LinkedHashMap<>();
        if (group == null) {
            own.putAll(who.nodes);
        } else {
            group.nodes.forEach(n -> own.put(n, 0L));
        }
        Map<String, Permissions.Grant> here = new LinkedHashMap<>();
        Permissions.parse(own.keySet()).stream().filter(x -> x.channel() == place).forEach(x -> here.merge(x.node(), x, (a, b) -> a.allow() ? b : a));
        Set<String> names = new java.util.LinkedHashSet<>(here.keySet());
        names.removeAll(Permissions.KNOWN.keySet());
        names.addAll(Permissions.KNOWN.keySet());
        List<Object> rows = new ArrayList<>();
        for (String n : names) {
            Permissions.Grant x = here.get(n);
            Permissions.Decision d = state.decide(levels, n, c);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("node", n);
            row.put("text", Permissions.KNOWN.getOrDefault(n, ""));
            row.put("own", x == null ? "" : x.allow() ? "allow" : "deny");
            row.put("until", x == null ? 0 : own.getOrDefault(x.toString(), 0L));
            row.put("yes", d == null ? Permissions.OPEN.contains(n) : d.grant().allow());
            row.put("from", d == null ? "" : d.level().name().isEmpty() ? "*" : d.level().name());
            row.put("because", d == null ? "" : d.grant().toString());
            rows.add(row);
        }
        List<Object> elsewhere = own.keySet().stream().map(Permissions::parse).filter(x -> x != null && x.channel() != 0 && x.channel() != place)
                .map(x -> state.channel(x.channel())).filter(java.util.Objects::nonNull).map(x -> (Object) x.id).distinct().toList();
        boolean edit = has(to, "group.edit") && (group != null ? over(to, group) : who.id.equals(to.member) || state.rank(state.members.get(to.member)) > state.rank(who)
                || state.groups(state.members.get(to.member)).contains(state.top()));
        tell(to, "inspect", "group", group == null ? 0 : group.id, "member", who == null ? "" : who.id, "channel", place, "edit", edit, "elsewhere", elsewhere, "rows", rows);
    }

    /** Also those who are not here, the last ones first. */
    private void members(Guest to, String search) {
        List<Object> all = new ArrayList<>();
        Set<String> now = new java.util.HashSet<>(here.values().stream().map(g -> g.member).toList());
        state.members.values().stream().filter(x -> x.name.toLowerCase(java.util.Locale.ROOT).contains(search) || x.teamSpeak.toLowerCase(java.util.Locale.ROOT).equals(search))
                .sorted(java.util.Comparator.comparing((State.Member x) -> !now.contains(x.id)).thenComparingLong(x -> -x.seen)).limit(200).forEach(x -> {
                    Map<String, Object> p = new LinkedHashMap<>();
                    p.put("member", x.id);
                    p.put("name", x.name);
                    p.put("teamSpeak", x.teamSpeak);
                    p.put("confirmed", x.confirmed);
                    p.put("avatar", x.avatar);
                    p.put("bot", !x.token.isEmpty());
                    p.put("here", now.contains(x.id));
                    p.put("seen", x.seen);
                    p.put("rank", state.rank(x));
                    p.put("groups", x.groups.entrySet().stream().map(e -> Map.of("id", e.getKey(), "until", e.getValue())).toList());
                    p.put("nodes", x.nodes.entrySet().stream().map(e -> Map.of("node", e.getKey(), "until", e.getValue())).toList());
                    all.add(p);
                });
        tell(to, "members", "members", all);
    }

    /** The groups that waited for this TeamSpeak identity. Only who could give them can confirm it. */
    private void welcomeBack(Guest g, Guest other) {
        State.Expected past = state.expected.get(other.teamSpeak);
        if (past == null) {
            return;
        }
        State.Member x = state.members.get(other.member);
        List<State.Group> groups = past.groups.stream().map(state::group).filter(java.util.Objects::nonNull).toList();
        groups.stream().filter(y -> !over(g, y)).findFirst().ifPresent(y -> {
            throw new No("This identity belongs to \"" + past.name + "\", who gets the group \"" + y.name + "\" with it. Only somebody above that group can confirm it.");
        });
        groups.forEach(y -> x.groups.putIfAbsent(y.id, 0L));
        past.rooms.forEach(x.rooms::putIfAbsent);
        x.about = x.about.isEmpty() ? past.about : x.about;
        state.expected.remove(other.teamSpeak);
        String names = String.join(", ", groups.stream().map(y -> y.name).toList());
        log("group", g, x, "From before: " + names);
        granted();
        event(List.of(other), "good", "\"" + g.name + "\" has confirmed your TeamSpeak identity. You have your groups from before again" + (names.isEmpty() ? "." : ": " + names));
    }

    private void group(Guest g, JsonNode m) {
        State.Member x = member(m);
        State.Group group = given(g, m);
        manage(g, x);
        boolean on = m.path("on").asBoolean(false);
        if (!on && group == state.top() && state.members.values().stream().filter(y -> state.groups(y).contains(group)).count() == 1 && state.groups(x).contains(group)) {
            throw new No("The last one in the highest group stays in it.");
        }
        long until = until(m);
        boolean had = x.groups.containsKey(group.id);
        if (!on && !had) {
            return;
        }
        if (on) {
            x.groups.put(group.id, until);
        } else {
            x.groups.remove(group.id);
        }
        heard("group", x, "group", group.id, "groupName", group.name, "on", on, "by", g.name);
        log("group", g, x, (on ? "Added to " : "Removed from ") + group.name + (until > 0 ? " for a time" : ""));
        granted();
        event(here.values(), "normal", "\"" + x.name + "\" was " + (on ? "added to" : "removed from") + " the group \"" + group.name + "\"" + (until > 0 ? " for a time" : "") + " by \"" + g.name + "\"");
    }

    /** Gives somebody a group in one channel, instead of the one they had there. Without a group it takes that away. */
    private void channelGroup(Guest g, JsonNode m) {
        State.Member x = member(m);
        State.Channel c = channel(m, "channel");
        need(g, "group.give", c);
        List<Permissions.Level> levels = state.levels(state.members.get(g.member));
        State.Group group = state.group(m.path("group").asInt(0));
        State.Group old = state.group(x.rooms.getOrDefault(c.id, 0));
        if (group != null && !group.channel) {
            throw new No("This group is not for channels.");
        }
        for (State.Group one : new State.Group[] {group, old}) {
            if (one != null && !gives(g, one, c, levels)) {
                throw new No("The group \"" + one.name + "\" is not below your own in this channel.");
            }
        }
        if (!x.id.equals(g.member)) {
            above(g, x);
        }
        if (group == old) {
            return;
        }
        if (group == null) {
            x.rooms.remove(c.id);
        } else {
            x.rooms.put(c.id, group.id);
        }
        String what = group == null ? "has no group any more" : "is now \"" + group.name + "\"";
        log("group", g, x, (group == null ? "No group" : group.name) + " in " + c.name);
        granted();
        event(here.values().stream().filter(o -> o.member.equals(x.id) || sees(o, c.id)).toList(), "normal",
                "\"" + x.name + "\" " + what + " in the channel \"" + c.name + "\", by \"" + g.name + "\"");
    }

    /** Groups and permissions for a time. */
    private void expire() {
        long now = System.currentTimeMillis();
        for (State.Member x : state.members.values()) {
            for (int id : x.groups.entrySet().stream().filter(e -> e.getValue() != 0 && e.getValue() <= now).map(Map.Entry::getKey).toList()) {
                x.groups.remove(id);
                granted();
                State.Group group = state.group(id);
                if (group != null) {
                    event(here.values().stream().filter(g -> g.member.equals(x.id)).toList(), "normal", "Your time in the group \"" + group.name + "\" is over.");
                }
            }
            if (x.nodes.values().removeIf(u -> u != 0 && u <= now)) {
                granted();
            }
        }
    }

    /** A new group, or another name, rank, parent or prefix. */
    private void groupEdit(Guest g, JsonNode m) {
        need(g, "group.edit");
        State.Group group = m.has("group") ? edited(g, m) : new State.Group();
        boolean top = group.id != 0 && group == state.top();
        String name = line(m.path("name").asString(group.name), 30);
        if (name.isEmpty() || state.groups.stream().anyMatch(x -> x != group && x.name.equalsIgnoreCase(name))) {
            throw new No("A group needs a name of its own.");
        }
        int rank = m.path("rank").asInt(group.id == 0 ? 1 : group.rank);
        if (group.everybody ? rank != 0 : rank < 1 || rank > 1000) {
            throw new No(group.everybody ? "The rank of this group is always 0." : "A rank is a number from 1 to 1000.");
        }
        if (rank != group.rank && (top ? state.groups.stream().anyMatch(x -> x != group && x.rank >= rank) : rank >= state.rank(state.members.get(g.member)))) {
            throw new No(top ? "The highest group stays the highest." : "The rank has to be below your own.");
        }
        int parent = m.path("parent").asInt(group.parent);
        State.Group from = state.group(parent);
        boolean channel = group.id == 0 ? m.path("channel").asBoolean(false) : group.channel;
        if (from != null && from.channel != channel) {
            throw new No("Groups of the server and groups for channels do not inherit from each other.");
        }
        if (from != null && from.rank >= rank || from == null && parent != 0 || state.groups.stream().anyMatch(x -> group.id != 0 && x.parent == group.id && x.rank <= rank)) {
            throw new No("A group inherits only from one with a lower rank.");
        }
        if (from != null && parent != group.parent) {
            state.brings(from).forEach(x -> holds(g, x));
        }
        if (group.id == 0) {
            if (state.groups.size() >= 200) {
                throw new No("There are too many groups.");
            }
            group.id = state.server.next++;
            state.groups.add(group);
        }
        log("permission", g, null, "Group " + name + ", rank " + rank);
        group.name = name;
        group.channel = channel;
        group.rank = rank;
        group.parent = parent;
        group.prefix = line(m.path("prefix").asString(group.prefix), 15);
        granted();
    }

    // ---- sound

    private void hears(Guest g) {
        State.Channel c = state.channel(g.channel);
        g.speaks = !g.muted && has(g, "voice.speak", c) && (c == null || !c.moderated || talks(g, c));
        g.hears = !g.deaf;
    }

    /** To everybody else in the channel, with the number of who speaks in front. */
    void sound(Guest g, byte[] packet) {
        if (!g.speaks || g.gone || g.id == 0 || packet.length == 0 || packet.length > 1000 || g.tooLoud()) {
            return;
        }
        g.spoken++;
        g.active = System.nanoTime();
        byte[] with = ByteBuffer.allocate(4 + packet.length).putInt(g.id).put(packet).array();
        Udp u = udp;
        for (Guest other : here.values()) {
            if (other != g && other.channel == g.channel && other.hears) {
                sent.addAndGet(with.length);
                if (u == null || !other.udp.hears || !u.send(other.udp, with)) {
                    other.wire.sound(with);
                }
            }
        }
    }
}
