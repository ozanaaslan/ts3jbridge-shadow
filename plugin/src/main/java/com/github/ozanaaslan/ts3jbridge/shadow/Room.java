package com.github.ozanaaslan.ts3jbridge.shadow;

import com.github.ozanaaslan.ts3jbridge.api.event.Subscription;
import com.github.ozanaaslan.ts3jbridge.api.ui.ServerPage;
import com.github.ozanaaslan.ts3jbridge.api.ui.ServerPage.Icon;
import com.github.ozanaaslan.ts3jbridge.api.ui.ServerPage.Item;
import com.github.ozanaaslan.ts3jbridge.api.ui.ServerPage.Line;
import com.github.ozanaaslan.ts3jbridge.api.ui.ServerPage.Mark;
import com.github.ozanaaslan.ts3jbridge.api.ui.ServerPage.Detail;
import com.github.ozanaaslan.ts3jbridge.api.ui.ServerPage.Row;
import com.github.ozanaaslan.ts3jbridge.api.ui.ServerPage.Tone;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;

/**
 * One Shadow server in its tab: the tree, the menus, the chat and the sound. On one thread, given by {@link World#run},
 * except for the menus, which only read.
 */
final class Room implements ShadowSession {

    /** What the module does for it. */
    interface World {
        /** Later, on the thread of the room. */
        void run(Runnable what);

        void after(double seconds, Runnable what);

        ServerPage page(String title);

        /** The fingerprint from last time, or empty. */
        String known(Address address);

        void remember(Address address, String fingerprint);

        Voice voice(Voice.Way way);

        short[] sound(String event);

        /** Mutes or gives back the microphone in TeamSpeak. */
        void teamSpeak(boolean muted);

        /** Asks for one or more values; nothing happens if the user cancels. */
        void ask(String text, String yes, List<Question.Field> fields, Consumer<List<String>> answer);

        /**
         * Opens a window.
         *
         * @param closed runs when it is closed, also by the user
         * @return closes it
         */
        Runnable window(String title, int width, int height, java.util.function.Supplier<javax.swing.JComponent> content, Runnable closed);

        /** Asks somebody on a TeamSpeak server who they are here. */
        void confirm(String teamSpeak, String member, Consumer<Boolean> answer);

        /** A folder for pictures from the server, empty at the start. */
        Path folder();

        /** Does something slow. */
        void background(Runnable what);

        /** How loud the sounds are that somebody plays to everybody, 0 for not at all. */
        double soundboard();

        /** Whether pictures are shown in the chat. */
        boolean showsPictures();

        /** Whether the user has blocked this person, here or in TeamSpeak's contacts. */
        boolean blocks(String member, String teamSpeak);

        void block(String member, boolean value);

        void copy(String text);

        /** Lets the user choose files. */
        void choose(boolean pictures, Consumer<List<Path>> files);

        /** The user's own avatar on a TeamSpeak server, if there is one. */
        Optional<Path> avatar();

        /** Puts a received file where the user wants such files, and gives its name; empty if there is no such place. */
        Optional<String> keep(Path file, String name) throws IOException;

        /**
         * The user follows a link to another server or to a call.
         *
         * @param from the TeamSpeak ID of the writer, or empty if it is not known for sure
         */
        void follow(String link, String from);

        /** Somebody wants the attention of the user. */
        void poke(String text);

        /** For other modules. */
        void post(ShadowEvent event);

        /** The tab is closed. */
        void closed(Room room);

        /** The user wants to talk there, and nowhere else. */
        default void speak(Room room) { }
    }

    private static final String[] RANKS = {"rankJoin", "rankLook", "rankRead", "rankTalk"};
    private static final String[] RANKED = {"Enter", "See who is in it", "Read the description", "Talk"};

    /** @param ranks the lowest ranks for {@link #RANKS}, 0 for any @param talks whether the user reaches that for talking */
    record Space(int id, int parent, String name, String topic, boolean locked, int limit, String description, boolean main,
                   boolean temporary, boolean moderated, boolean text, String owner, boolean yours, Set<Object> may, String icon, boolean hidden, boolean secret, List<Integer> gives, String salt, List<Integer> ranks, boolean talks) {
        private static final java.util.regex.Pattern SPACER = java.util.regex.Pattern.compile("\\[[*lcr]?spacer[^\\]]*\\]");

        /** Something between the channels, as in TeamSpeak. */
        boolean spacer() {
            return parent == 0 && !temporary && SPACER.matcher(name).lookingAt();
        }

        /** Without what only says how it looks. */
        String title() {
            String s = spacer() ? SPACER.matcher(name).replaceFirst("").strip() : name;
            return s.isEmpty() ? name : s;
        }
    }

    record Group(int id, String name, boolean everybody, int rank, int parent, String prefix, String icon, boolean give, boolean edit, boolean channel) {}

    record Guest(int id, String member, String name, int channel, boolean muted, boolean deaf, long since, String teamSpeak, boolean confirmed, List<Integer> groups,
                 String about, boolean away, String awayText, boolean talk, boolean asks, String avatar, String prefix, Sealed.Card card, int room, String expected, boolean quiet, boolean keyless, String client) {
        String chat() {
            return "p" + member;
        }

        /** Somebody who was here and is not now. */
        static Guest absent(Map<String, Object> m) {
            return new Guest(0, Json.text(m, "member"), CallView.name(Json.text(m, "name")), 0, false, false, 0, "", false, List.of(), "", false, "", false, false, "", "",
                    new Sealed.Card(Json.text(m, "key"), Json.text(m, "box")), 0, "", false, false, "");
        }
    }

    /** What is in a private message; only the two people see it. */
    private record Letter(String text, Shared file) {
        String write() {
            return file == null ? Json.write("text", text) : Json.write("text", text, "file", file.id(), "name", file.name(), "size", file.size(), "key", file.key());
        }

        static Letter read(String json) {
            Map<String, Object> m = Json.read(json);
            boolean file = Json.text(m, "file").matches("[A-Za-z0-9_-]{10,40}") && Json.text(m, "key").matches("[A-Za-z0-9_-]{43}");
            return new Letter(Json.text(m, "text"), !file ? null : new Shared(Json.text(m, "file"), CallView.line(Json.text(m, "name"), 120), Json.big(m, "size"), Json.text(m, "key")));
        }
    }

    /** On its way to somebody who is not here. @param chat null if there is no tab for it yet */
    private record Waiting(Letter letter, String chat, Path local) {}

    record Ban(String member, String name, String reason) {}

    record State(String name, int slots, boolean password, int you, long largest, int video, Set<Object> may, List<Space> channels, List<Group> groups, Map<Integer, Guest> people, List<Ban> bans, String banner, String bannerLink, boolean opus, long started, String version, String tunnel) {
        /** Anywhere on the server. */
        boolean may(String node) {
            return may.contains(node);
        }

        /** In this channel. */
        boolean may(String node, Space c) {
            return (c == null || c.may.isEmpty() ? may : c.may).contains(node);
        }

        Guest me() {
            return people.get(you);
        }

        private static List<Integer> numbers(Map<String, Object> m, String key) {
            return Json.list(m, key).stream().filter(x -> x instanceof Double).map(x -> ((Double) x).intValue()).toList();
        }

        static State of(Map<String, Object> m) {
            List<Space> channels = Json.maps(m, "channels").stream().map(c -> new Space(Json.number(c, "id"), Json.number(c, "parent"),
                    CallView.line(Json.text(c, "name"), 40), Json.text(c, "topic"), Json.yes(c, "locked"), Json.number(c, "limit"),
                    Json.text(c, "description"), Json.yes(c, "main"), Json.yes(c, "temporary"), Json.yes(c, "moderated"), Json.yes(c, "text"),
                    CallView.name(Json.text(c, "owner")), Json.yes(c, "yours"), Set.copyOf(Json.list(c, "may")), Json.text(c, "icon"), Json.yes(c, "hidden"), Json.yes(c, "secret"), numbers(c, "gives"), Json.text(c, "salt"), java.util.stream.Stream.of(RANKS).map(r -> Json.number(c, r)).toList(), Json.yes(c, "talks"))).toList();
            List<Group> groups = Json.maps(m, "groups").stream().map(g -> new Group(Json.number(g, "id"), CallView.name(Json.text(g, "name")),
                    Json.yes(g, "everybody"), Json.number(g, "rank"), Json.number(g, "parent"), CallView.line(Json.text(g, "prefix"), 15), Json.text(g, "icon"), Json.yes(g, "give"), Json.yes(g, "edit"), Json.yes(g, "channel"))).toList();
            Map<Integer, Guest> people = new LinkedHashMap<>();
            for (Map<String, Object> p : Json.maps(m, "people")) {
                people.put(Json.number(p, "id"), new Guest(Json.number(p, "id"), Json.text(p, "member"), CallView.name(Json.text(p, "name")),
                        Json.number(p, "channel"), Json.yes(p, "muted"), Json.yes(p, "deaf"), Json.big(p, "since"), Json.text(p, "teamSpeak"),
                        Json.yes(p, "confirmed"), numbers(p, "groups"),
                        Json.text(p, "about"), Json.yes(p, "away"), Json.text(p, "awayText"), Json.yes(p, "talk"), Json.yes(p, "asks"), Json.text(p, "avatar"),
                        CallView.line(Json.text(p, "prefix"), 15), new Sealed.Card(Json.text(p, "key"), Json.text(p, "box")), Json.number(p, "room"), CallView.line(Json.text(p, "expected"), 300), Json.yes(p, "quiet"), Json.yes(p, "keyless"), CallView.line(Json.text(p, "client"), 80)));
            }
            List<Ban> bans = Json.maps(m, "bans").stream().map(b -> new Ban(Json.text(b, "member"), CallView.name(Json.text(b, "name")), Json.text(b, "reason"))).toList();
            return new State(CallView.line(Json.text(m, "name"), 60), Json.number(m, "slots"), Json.yes(m, "password"), Json.number(m, "you"), Json.big(m, "largest"), Json.number(m, "video"), Set.copyOf(Json.list(m, "may")),
                    channels, groups, people, bans, Json.text(m, "banner"), Json.text(m, "bannerLink"), !Json.text(m, "codec").equals("adpcm"), Json.big(m, "started"), CallView.line(Json.text(m, "version"), 40), Json.text(m, "tunnel").matches("[a-z2-7]{52}\\.iroh") ? Json.text(m, "tunnel") : "");
        }
    }

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final int TRIES = 60;
    private static final int HOLD = 3;
    private static final int WIDE = 1000; // of the banner
    private static final int HIGH = 250;

    private final World world;
    private final Identity identity;
    private final ServerPage page;
    private volatile Remote.Login login;
    private volatile Remote remote;
    private volatile ChannelKey.Veil veil;
    private volatile ChannelKey.Veil.Now cover = new ChannelKey.Veil.Now(true, null, "");
    private final Map<String, ChannelKey> keys = new java.util.concurrent.ConcurrentHashMap<>(); // of channels, by their salt
    private int sealedIn; // the encrypted channel the user is or wants to be in, 0 for another one
    private final Map<String, ChannelKey> tried = new HashMap<>(); // the same, not confirmed yet
    private boolean agreeing; // the user is asked whether to go on without encryption
    private int entering; // the encrypted channel the user is on the way to
    private int unlocking; // the channel whose password the user is asked for
    private volatile State state;
    private volatile Voice voice;
    private volatile boolean muted;
    private volatile boolean deaf;
    private String away; // null: here
    private int wanted;  // the channel the user chose last
    private final Set<String> quiet = ConcurrentHashMap.newKeySet(); // members the user does not want to hear
    private volatile boolean idle; // the microphone is on another server
    private volatile boolean elsewhere; // the user talks in a private call
    private final Map<String, Double> volumes = new ConcurrentHashMap<>(); // by member, for this session
    private final List<BiPredicate<String, String>> writers = new CopyOnWriteArrayList<>();
    private final List<Consumer<String>> fronts = new CopyOnWriteArrayList<>();
    private volatile String front = CHANNEL;
    private volatile RanksView ranks; // the window, if it is open
    private Runnable closeRanks;
    private volatile RanksView.Desk desk;
    private final Map<Integer, Integer> news = new HashMap<>(); // unread messages in text channels whose chat is closed
    private final Map<Integer, Log> logs = new HashMap<>(); // of the open ones, by their channel
    private volatile Web web;
    private static final java.util.concurrent.atomic.AtomicLong NUMBERS = new java.util.concurrent.atomic.AtomicLong();

    /** For what stands beside the servers of TeamSpeak: less than 0, and never the same again. */
    static long nextNumber() {
        return NUMBERS.decrementAndGet();
    }

    private final long number = nextNumber();
    private Lines lines; // guarded by this
    private final List<java.util.function.Function<Person, List<Item>>> entries = new CopyOnWriteArrayList<>();
    private final Map<String, Map<Integer, Path>> signs = new ConcurrentHashMap<>();
    private volatile InfoView info; // the window about one person, if it is open
    private int infoOf;
    private Runnable closeInfo;
    private final Map<Integer, Waiting> waiting = new HashMap<>();
    private final Set<String> opened = new java.util.HashSet<>(); // private messages that were here: the server must not show one twice
    private final Map<Integer, Upload> uploads = new HashMap<>();
    private int nextUpload = 1;
    private final Map<String, Shared> links = new ConcurrentHashMap<>();  // those in the chat, by their address
    private final Map<String, Path> avatars = new ConcurrentHashMap<>();  // by their ID on the server
    private final Set<String> fetching = ConcurrentHashMap.newKeySet();
    private final Map<Integer, Integer> talks = new HashMap<>();
    private final Set<Integer> talking = ConcurrentHashMap.newKeySet();
    private List<Row> rows = List.of();
    private int tries;
    private int ticks;
    private boolean leaving;
    private boolean gone;

    /** On its way to the server. @param chat null for a picture */
    private record Upload(Path file, String name, String chat, DoubleConsumer progress, CompletableFuture<Shared> done, Path sealed, String key) {
        private static final String AVATAR = "avatar";
        private static final String BANNER = "banner";
        private static final String SOUND = "sound "; // and its name
        private static final String ROOM = "channel-icon "; // and the number of the channel
        private static final String ICON = "icon "; // and the number of the group

        static Upload picture(Path file, String kind) {
            return new Upload(file, kind, null, p -> { }, new CompletableFuture<>());
        }

        Upload(Path file, String name, String chat, DoubleConsumer progress, CompletableFuture<Shared> done) {
            this(file, name, chat, progress, done, null, "");
        }

        /** What the server gets. */
        Path body() {
            return sealed == null ? file : sealed;
        }

        void end() {
            if (sealed != null) {
                sealed.toFile().delete();
            }
        }
    }

    Room(World world, Identity identity, Remote.Login login) {
        this.world = world;
        this.identity = identity;
        this.login = login;
        Tunnels.hold(login.address());
        page = world.page("Shadow: " + login.address().brief());
        page.openChat(CHANNEL, Icon.CHANNEL, "Channel", true).onSend((chat, text) -> world.run(() -> {
                    if (writers.stream().noneMatch(w -> w.test(chat, text))) {
                        write(chat, text);
                    }
                }))
                .onFiles((chat, files) -> world.run(() -> send(chat, files))).onLink(this::link).onChat(chat -> {
                    front = chat;
                    fronts.forEach(f -> f.accept(chat));
                }).onTop(this::older).onMenu(this::menu).onClose(() -> world.run(this::close))
                .onActivate(id -> {
                    if (id.startsWith("c")) {
                        world.run(() -> enter(Integer.parseInt(id.substring(1))));
                    }
                }).onDrag((from, to) -> world.run(() -> drag(from, to))).onMuteButton(speakers -> world.run(() -> {
                    if (speakers) {
                        deafen(!deaf);
                    } else {
                        mute(!muted());
                    }
                })).show();
        connect();
    }

    // ---- the connection

    private void connect() {
        page.event(Tone.NORMAL, tries == 0 ? "Connecting to " + login.address() + "..." : "Trying to connect again...");
        Address address = login.address();
        Remote[] mine = new Remote[1];
        mine[0] = remote = new Remote(login, identity, world.known(address), new Remote.Events() {
            private void later(Runnable what) {
                world.run(() -> {
                    if (remote == mine[0] && !gone) {
                        what.run();
                    }
                });
            }

            @Override
            public void message(String kind, Map<String, Object> m) {
                later(() -> received(kind, m));
            }

            @Override
            public void ended(String why, boolean again) {
                later(() -> over(why, again));
            }

            @Override
            public void changed(String fingerprint) {
                later(() -> ask("The server has changed\nThe certificate of " + address + " is not the one from last time.\n\nEither the server was set up anew, or somebody is between you and "
                        + "the server. Ask its operator if you do not know why.", "Trust the new one", List.of(), a -> {
                            world.remember(address, fingerprint);
                            again();
                        }));
            }

            @Override
            public void trusted(String fingerprint) {
                later(() -> world.remember(address, fingerprint));
            }
        });
    }

    private void received(String kind, Map<String, Object> m) {
        switch (kind) {
            case "welcome" -> {
                tries = 0;
                closeWeb(); // the certificate may be another one
                login = new Remote.Login(login.address(), login.name(), login.password(), "", login.teamSpeak()); // a privilege key works once
                page.event(Tone.GOOD, Json.text(m, "text"));
                page.event(Tone.GOOD, "Connected to server: \"" + CallView.line(Json.text(m, "name"), 60) + "\"");
                page.event(Tone.NORMAL, "Your microphone in TeamSpeak is muted while you are here. Use a headset to avoid echo.");
                world.teamSpeak(true); // first: nothing said here may reach the other server
                sealedIn = 0;
                entering = 0;
                agreeing = false;
                cover(new ChannelKey.Veil.Now(true, null, "")); // nothing goes out before it is known where
                ChannelKey.Veil way = new ChannelKey.Veil(remote, id -> {
                    State s = state;
                    Guest g = s == null ? null : s.people.get(id);
                    return g == null ? null : g.member;
                });
                veil = way;
                way.now(cover);
                Voice v = world.voice(way);
                voice = v;
                v.mute(muted() || elsewhere);
                v.volume(deaf ? 0 : 1);
                v.play(world.sound("CONNECTION_CONNECTED"));
                status();
            }
            case "state" -> {
                State old = state;
                State now = State.of(m);
                state = now;
                if (voice != null) {
                    voice.opus(now.opus);
                }
                if (old == null) { // connected, maybe again: what was written meanwhile is missing
                    now.channels.stream().filter(c -> c.text && page.hasChat(textChat(c))).forEach(this::reload);
                }
                covered(old, now);
                noises(old, now);
                Lines l = lines();
                if (l != null && old != null && old.me() != null && now.me() != null && old.me().channel != now.me().channel) {
                    l.moved();
                }
                if (old != null && old.me() != null && now.me() != null && old.me().channel != now.me().channel) {
                    silence();
                }
                tellModules(old, now);
                Voice v = voice;
                if (v != null) {
                    if (old != null) {
                        old.people.keySet().stream().filter(id -> !now.people.containsKey(id)).forEach(id -> {
                            v.forget(id);
                            silence(id);
                        });
                    }
                    now.people.values().forEach(p -> v.volume(p.id, loudness(p)));
                }
                page.setTitle("Shadow: " + CallView.name(now.name));
                Space in = now.me() == null ? null : channel(now, now.me().channel);
                if (in != null) {
                    page.openChat(CHANNEL, Icon.CHANNEL, in.title(), false);
                }
                avatars(now);
                RanksView r = ranks;
                if (r != null) {
                    r.state(now);
                }
                draw();
            }
            case "event" -> {
                if (Json.text(m, "tone").equals("bad")) {
                    bad(Json.text(m, "text"));
                } else {
                    page.event(Json.text(m, "tone").equals("good") ? Tone.GOOD : Tone.NORMAL, Json.text(m, "text"));
                }
            }
            case "chat" -> {
                String to = Json.text(m, "to");
                Guest from = state == null ? null : state.people.get(Json.number(m, "from"));
                if (from == null || blocks(from)) {
                    return;
                }
                Map<String, Object> f = Json.map(m, "file");
                Shared file = file(f);
                String chat = to.equals("server") ? SERVER : to.equals("person") ? from.chat() : CHANNEL;
                if (to.equals("person")) {
                    letter(from, Json.text(m, "sealed"), "");
                } else if (chat.equals(CHANNEL) && cover.secret()) {
                    sealed(from, Json.text(m, "sealed"));
                } else {
                    shown(from, chat, false, Json.text(m, "text"), file, null);
                }
            }
            case "unlocked" -> unlocked(Json.number(m, "channel"), Json.yes(m, "good"));
            case "say" -> { // an automation, a bot, or somebody in the web panel
                Guest from = Guest.absent(m);
                boolean all = Json.text(m, "to").equals("server");
                shown(from, all ? SERVER : CHANNEL, false, (!all && cover.secret() ? "(not encrypted) " : "") + Json.text(m, "text"), null, null);
            }
            case "post" -> {
                Space c = channel(state, Json.number(m, "channel"));
                if (c != null) {
                    posted(c, Json.map(m, "message"));
                }
            }
            case "history" -> {
                Space c = channel(state, Json.number(m, "channel"));
                if (c != null) {
                    history(c, m);
                }
            }
            case "cleared" -> {
                Space c = channel(state, Json.number(m, "channel"));
                if (c != null) {
                    news.remove(c.id);
                    page.event(Tone.NORMAL, "The log of \"" + c.title() + "\" was cleared by \"" + CallView.name(Json.text(m, "by")) + "\"");
                    if (logs.containsKey(c.id)) {
                        reload(c);
                    }
                    draw();
                }
            }
            case "code" -> {
                String code = Json.text(m, "code");
                String text = "Your one-time code for the web panel of this server: " + code + "\n\nSomebody at your internet connection has just opened its login page. If that was not you, ignore this. Never give the code to anybody.";
                page.event(Tone.GOOD, text.replace("\n\n", ". "));
                world.poke(text);
            }
            case "mail" -> {
                String when = TIME.format(Instant.ofEpochMilli(Json.big(m, "time")));
                Guest from = Guest.absent(m);
                if (from.member.isEmpty()) {
                    bad("From the server, " + when + ": " + Json.text(m, "text"));
                } else if (!blocks(from)) {
                    letter(from, Json.text(m, "sealed"), when);
                }
            }
            case "found" -> {
                Waiting w = waiting.remove(Json.number(m, "number"));
                Guest to = Guest.absent(m);
                State s = state;
                if (w == null || s == null || s.me() == null) {
                    return;
                }
                try {
                    tell("t", "mail", "member", to.member, "sealed", Sealed.seal(identity, to.card, to.member, w.letter.write()));
                    if (w.chat == null) {
                        page.openChat(to.chat(), Icon.SILENT, to.name, true);
                    }
                    shown(s.me(), to.chat(), true, w.letter.text, w.letter.file, w.local);
                } catch (IOException e) {
                    bad(to.card.box().isEmpty() ? "\"" + to.name + "\" has not been here for a long time and has no key for private messages yet." : e.getMessage());
                }
            }
            case "warned" -> {
                String text = "You were warned by \"" + CallView.name(Json.text(m, "name")) + "\"" + (Json.text(m, "text").isEmpty() ? "." : ": " + Json.text(m, "text"));
                bad(text);
                noise("OTHER_RECEIVED_POKE");
                world.poke(text);
            }
            case "info" -> info(m);
            case "line" -> {
                Lines l = lines();
                if (l != null) {
                    l.open(Json.text(m, "word"));
                }
            }
            case "upload" -> {
                Upload u = uploads.get(Json.number(m, "number"));
                if (u != null && !Json.text(m, "problem").isEmpty()) {
                    failed(Json.number(m, "number"), Json.text(m, "problem"));
                } else if (u != null) {
                    bring(Json.number(m, "number"), u, Json.text(m, "word"));
                }
            }
            case "sounds" -> {
                sounds = Json.maps(m, "sounds").stream().map(x -> new Sound(Json.text(x, "id"), CallView.name(Json.text(x, "name")), Json.number(x, "milliseconds") / 1000.0, CallView.name(Json.text(x, "by"))))
                        .filter(x -> x.id().matches("[A-Za-z0-9_-]{10,60}")).toList();
                longestSound = Json.number(m, "most") > 0 ? Json.number(m, "seconds") : 0;
                if (state != null) { // else it comes with the event that the user is connected
                    world.post(new ShadowEvent.Sounds(this));
                }
            }
            case "sound" -> played(Json.number(m, "from"), Json.text(m, "id"));
            case "soundStop" -> silence(Json.number(m, "from"));
            case "uploaded" -> {
                Upload u = uploads.remove(Json.number(m, "number"));
                if (u == null) {
                    return;
                }
                u.end();
                Shared file = u.key.isEmpty() ? new Shared(Json.text(m, "id"), Json.text(m, "name"), Json.big(m, "size"))
                        : new Shared(Json.text(m, "id"), u.name, Sealed.openSize(Json.big(m, "size")), u.key);
                if (u.chat != null) {
                    say(u.chat, "", file, u.file);
                }
                u.done.complete(file);
            }
            case "members" -> {
                RanksView r = ranks;
                if (r != null) {
                    r.members(m);
                }
            }
            case "inspect" -> {
                RanksView r = ranks;
                if (r != null) {
                    r.inspected(m);
                }
            }
            case "poke" -> {
                String text = "\"" + CallView.name(Json.text(m, "name")) + "\" pokes you" + (Json.text(m, "text").isEmpty() ? "." : ": " + Json.text(m, "text"));
                Guest from = state == null ? null : state.people.get(Json.number(m, "from"));
                if (from == null || !quiet.contains(from.member) && !blocks(from)) {
                    bad(text);
                    noise("OTHER_RECEIVED_POKE");
                    world.poke(text);
                    if (from != null) {
                        world.post(new ShadowEvent.Poked(this, person(from), Json.text(m, "text")));
                    }
                }
            }
            default -> { }
        }
    }

    /** The last picture from the server, null while not connected. */
    State state() {
        return state;
    }

    private double loudness(Guest g) {
        return quiet.contains(g.member) || blocks(g) ? 0 : volumes.getOrDefault(g.member, 1.0);
    }

    // ---- for other modules

    private Person person(Guest g) {
        return new Person(g.id, g.member, g.name, g.channel, g.muted, g.deaf, g.away, talking.contains(g.id), g.teamSpeak, g.confirmed);
    }

    private void tellModules(State old, State now) {
        if (old == null) {
            world.post(new ShadowEvent.Connected(this));
            return;
        }
        for (Guest g : now.people.values()) {
            Guest before = old.people.get(g.id);
            if (before == null) {
                world.post(new ShadowEvent.Joined(this, person(g)));
            } else if (before.channel != g.channel) {
                world.post(new ShadowEvent.Moved(this, person(g), before.channel));
            }
        }
        old.people.values().stream().filter(g -> !now.people.containsKey(g.id)).forEach(g -> world.post(new ShadowEvent.Left(this, person(g))));
    }

    @Override
    public boolean isServer() {
        return true;
    }

    @Override
    public String name() {
        State s = state;
        return s == null ? login.address().toString() : s.name;
    }

    @Override
    public boolean isConnected() {
        return state != null;
    }

    @Override
    public Optional<Person> self() {
        State s = state;
        return Optional.ofNullable(s == null || s.me() == null ? null : person(s.me()));
    }

    @Override
    public List<Person> people() {
        State s = state;
        return s == null ? List.of() : s.people.values().stream().map(this::person).toList();
    }

    @Override
    public List<Channel> channels() {
        State s = state;
        return s == null ? List.of() : s.channels.stream().map(c -> new Channel(c.id, c.parent, c.name, c.topic)).toList();
    }

    @Override
    public void say(String text) {
        say(CHANNEL, text);
    }

    @Override
    public void say(String chat, String text) {
        world.run(() -> write(chat, text));
    }

    @Override
    public boolean isEncrypted() {
        return cover.secret();
    }

    @Override
    public long largestFile() {
        State s = state;
        return s == null || !s.may("files.send") ? 0 : s.largest;
    }

    @Override
    public CompletableFuture<Shared> share(String chat, Path file, DoubleConsumer progress) {
        CompletableFuture<Shared> done = new CompletableFuture<>();
        world.run(() -> prepare(new Upload(file, file.getFileName().toString(), chat, progress, done)));
        return done;
    }

    @Override
    public CompletableFuture<Path> fetch(Shared file, Path to, DoubleConsumer progress) {
        CompletableFuture<Path> done = new CompletableFuture<>();
        world.background(() -> {
            try {
                load(file, to, progress);
                done.complete(to);
            } catch (IOException | RuntimeException e) {
                done.completeExceptionally(e);
            }
        });
        return done;
    }

    @Override
    public String link(Shared file) {
        return Web.link(login.address(), file.id(), file.name());
    }

    @Override
    public Optional<Path> avatar(Person person) {
        State s = state;
        Guest g = s == null ? null : s.people.get(person.id());
        return Optional.ofNullable(g == null ? null : avatars.get(g.avatar));
    }

    @Override
    public String chatInFront() {
        return front;
    }

    @Override
    public Subscription onChat(Consumer<String> handler) {
        fronts.add(handler);
        return () -> fronts.remove(handler);
    }

    @Override
    public Subscription onWrite(BiPredicate<String, String> handler) {
        writers.add(handler);
        return () -> writers.remove(handler);
    }

    private synchronized Lines lines() {
        return lines;
    }

    @Override
    public synchronized Optional<com.github.ozanaaslan.ts3jbridge.direct.Circle> circle(String kind) {
        State s = state;
        if (s == null || s.me() == null) {
            return Optional.empty();
        }
        if (lines == null) {
            Address address = login.address();
            lines = new Lines(new Lines.World() {
                @Override
                public void word() {
                    world.run(() -> tell("t", "line"));
                }

                @Override
                public boolean blocks(String member, String teamSpeak) {
                    return world.blocks(member, teamSpeak);
                }

                @Override
                public ChannelKey.Veil.Now key(int channel) {
                    State now = state;
                    ChannelKey.Veil.Now c = cover;
                    Space in = now == null || now.me() == null || now.me().channel != channel ? null : channel(now, channel);
                    return in != null && (!c.secret() || !in.salt.isEmpty()) ? c : new ChannelKey.Veil.Now(true, null, "");
                }
            }, address, world.known(address), number);
        }
        return Optional.of(lines.ring(kind, s.me().channel));
    }

    private synchronized void closeLines() {
        if (lines != null) {
            lines.close();
            lines = null;
        }
        signs.clear();
    }

    @Override
    public int video() {
        State s = state;
        return s == null ? 0 : s.video;
    }

    @Override
    public Subscription onMenu(java.util.function.Function<Person, List<Item>> more) {
        entries.add(more);
        return () -> entries.remove(more);
    }

    private List<Item> more(Guest g) {
        return entries.stream().flatMap(f -> f.apply(person(g)).stream()).toList();
    }

    @Override
    public void sign(int person, String key, java.awt.image.BufferedImage picture) {
        Map<Integer, Path> of = signs.computeIfAbsent(key, k -> new ConcurrentHashMap<>());
        if (picture == null) {
            of.remove(person);
        } else {
            Path file = world.folder().resolve("sign-" + System.nanoTime() + ".png");
            try {
                javax.imageio.ImageIO.write(picture, "png", file.toFile());
                of.put(person, file);
            } catch (IOException e) {
                return;
            }
        }
        world.run(this::draw);
    }

    @Override
    public void play(short[] sound) {
        Voice v = voice;
        if (v != null && !deaf) {
            v.play(sound);
        }
    }

    // ---- the soundboard of the server

    private volatile List<Sound> sounds = List.of();
    private volatile int longestSound;
    private final Map<Integer, Integer> starts = new HashMap<>(); // the last sound of each person, by a number that goes up
    private final Map<Integer, Playing> playing = new HashMap<>();
    private int start;

    private void played(int from, String id) {
        silence(from);
        State s = state;
        Guest g = s == null ? null : s.people.get(from);
        if (deaf || world.soundboard() <= 0 || g != null && blocks(g)) {
            return;
        }
        int mine = ++start;
        starts.put(from, mine);
        sound(id).thenAccept(sound -> world.run(() -> {
            Voice v = voice;
            if (v != null && starts.getOrDefault(from, 0) == mine) {
                playing.put(from, v.hear(sound, from, world.soundboard() * (g == null || from == s.you ? 1 : loudness(g))));
            }
        }));
    }

    private void silence(int from) {
        starts.remove(from);
        Playing p = playing.remove(from);
        if (p != null) {
            p.stop();
        }
    }

    private void silence() {
        starts.clear();
        playing.values().forEach(Playing::stop);
        playing.clear();
    }

    @Override
    public Optional<Playing> speak(short[] sound, double others) {
        return Optional.ofNullable(voice).map(v -> v.say(sound, others));
    }

    @Override
    public Optional<Playing> listen(short[] sound, double volume) {
        return Optional.ofNullable(voice).map(v -> v.hear(sound, -1, volume));
    }

    @Override
    public List<Sound> sounds() {
        return sounds;
    }

    @Override
    public int longestSound() {
        return longestSound;
    }

    @Override
    public void playSound(String id) {
        world.run(() -> tell("t", "sound", "id", id));
    }

    @Override
    public void stopSound() {
        world.run(() -> tell("t", "soundStop"));
    }

    @Override
    public CompletableFuture<short[]> sound(String id) {
        CompletableFuture<short[]> done = new CompletableFuture<>();
        if (!id.matches("[A-Za-z0-9_-]{10,60}")) {
            done.completeExceptionally(new IOException("There is no such sound."));
            return done;
        }
        world.background(() -> {
            Path file = world.folder().resolve("sound-" + id);
            try {
                if (!Files.exists(file)) {
                    Path part = world.folder().resolve("sound-" + System.nanoTime() + ".part");
                    web().get("/sounds/" + id, part, 1_000_000, p -> { });
                    Files.move(part, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                done.complete(Adpcm.decodeAll(Files.readAllBytes(file)));
            } catch (IOException | RuntimeException e) {
                done.completeExceptionally(e);
            }
        });
        return done;
    }

    @Override
    public CompletableFuture<Void> addSound(String name, short[] sound) {
        CompletableFuture<Shared> done = new CompletableFuture<>();
        world.background(() -> {
            Path file = world.folder().resolve("sound-" + System.nanoTime() + ".new");
            try {
                Files.write(file, Adpcm.encode(sound));
                done.whenComplete((s, e) -> file.toFile().delete());
                world.run(() -> prepare(new Upload(file, Upload.SOUND + name, null, p -> { }, done)));
            } catch (IOException | RuntimeException e) {
                done.completeExceptionally(e);
            }
        });
        return done.thenApply(s -> null);
    }

    @Override
    public void renameSound(String id, String name) {
        world.run(() -> tell("t", "soundEdit", "id", id, "name", name));
    }

    @Override
    public void removeSound(String id) {
        world.run(() -> tell("t", "soundDelete", "id", id));
    }

    @Override
    public boolean may(String permission) {
        State s = state;
        if (permission.equals("whiteboard.use") && cover.secret()) {
            return false; // the server keeps the boards, so it would have to read them
        }
        return s != null && s.me() != null && s.may(permission, channel(s, s.me().channel));
    }

    private final List<java.util.function.Function<Channel, List<Item>>> channelEntries = new java.util.concurrent.CopyOnWriteArrayList<>();

    @Override
    public Subscription onChannelMenu(java.util.function.Function<Channel, List<Item>> more) {
        channelEntries.add(more);
        return () -> channelEntries.remove(more);
    }

    /** Says that something did not work. */
    void bad(String text) {
        page.event(Tone.BAD, text);
        world.post(new ShadowEvent.Problem(this, text));
    }

    @Override
    public ServerPage page() {
        return page;
    }

    @Override
    public void sayTo(Person person, String text) {
        say(person.chat(), text);
    }

    @Override
    public void poke(Person person, String text) {
        world.run(() -> tell("t", "poke", "who", person.id(), "text", text));
    }

    @Override
    public void join(Channel channel) {
        world.run(() -> join(channel.id()));
    }

    private void noise(String event) {
        Voice v = voice;
        if (v != null && !deaf) {
            v.play(world.sound(event));
        }
    }

    /** What TeamSpeak would play for the difference. */
    private void noises(State old, State now) {
        if (old == null || old.me() == null || now.me() == null || old.you != now.you) {
            return;
        }
        int was = old.me().channel;
        int is = now.me().channel;
        if (was != is) {
            noise(is == wanted ? "YOU_SWITCHED_CHANNEL" : "YOU_WERE_MOVED_TO_DIFFERENT_CHANNEL");
            wanted = 0;
            return;
        }
        for (Guest g : now.people.values()) {
            Guest before = old.people.get(g.id);
            if (g.channel == is && before == null) {
                noise("CLIENT_CONNECTION_CONNECTED_CURRENT_CHANNEL");
            } else if (before != null && before.channel != g.channel && (g.channel == is || before.channel == is)) {
                noise(g.channel == is ? "CLIENT_SWITCHED_TO_CURRENT_CHANNEL_APPEARS" : "CLIENT_SWITCHED_FROM_CURRENT_CHANNEL_DISAPPEARS");
            }
        }
        if (old.people.values().stream().anyMatch(g -> g.channel == is && !now.people.containsKey(g.id))) {
            noise("CLIENT_CONNECTION_DISCONNECTED_CURRENT_CHANNEL");
        }
    }

    private void over(String why, boolean again) {
        boolean was = state != null;
        bad(why);
        quiet(was ? again ? "CONNECTION_LOST_CONNECTION" : "CONNECTION_DISCONNECTED" : "");
        if (again && (was || tries > 0) && tries < TRIES) { // not after the first try: then the address is wrong
            tries++;
            Remote mine = remote;
            world.after(Math.min(30, 2 + tries * 2), () -> {
                if (remote == mine && !gone && !leaving) {
                    connect();
                }
            });
        } else {
            leaving = true;
        }
        draw();
    }

    /** Ends the sound, with a last one of TeamSpeak. */
    private void quiet(String event) {
        Voice v = voice;
        boolean was = state != null;
        voice = null;
        state = null;
        if (closeRanks != null) {
            closeRanks.run();
            closeRanks = null;
        }
        if (closeInfo != null) {
            closeInfo.run();
            closeInfo = null;
        }
        waiting.clear();
        closeLines();
        silence();
        sounds = List.of();
        longestSound = 0;
        List.copyOf(uploads.keySet()).forEach(n -> failed(n, "The connection was lost."));
        talks.clear();
        talking.clear();
        if (was) {
            world.post(new ShadowEvent.Disconnected(this));
        }
        if (v != null) {
            v.mute(true);
            short[] last = event.isEmpty() || deaf ? new short[0] : world.sound(event);
            v.play(last);
            world.after(last.length / 48_000.0 + 0.3, v::close);
            world.teamSpeak(false);
        }
    }

    private void leave() {
        leaving = true;
        Remote r = remote;
        remote = null;
        if (r != null) {
            r.close();
        }
        if (state != null) {
            page.event(Tone.NORMAL, "Disconnected from server");
        }
        quiet("CONNECTION_DISCONNECTED");
        draw();
    }

    /** Leaves and takes the tab away. */
    void close() {
        if (!gone) {
            leave();
            gone = true;
            closeWeb();
            Tunnels.release(login.address());
            page.remove();
            world.closed(this);
        }
    }

    private void again() {
        leaving = false;
        tries = 0;
        connect();
    }

    void tell(Object... pairs) {
        Remote r = remote;
        if (r != null) {
            r.say(pairs);
        }
    }

    /** A window; its answer does not count any more once the tab is closed. */
    private void ask(String text, String yes, List<Question.Field> fields, Consumer<List<String>> answer) {
        world.ask(text, yes, fields, a -> {
            if (!gone) {
                answer.accept(a);
            }
        });
    }

    // ---- what the user does

    /** A double click: into the channel, or only its chat if it is one for writing. */
    private void enter(int id) {
        State s = state;
        Space c = s == null ? null : channel(s, id);
        if (c == null || !c.text) {
            join(id);
        } else {
            boolean there = page.hasChat(textChat(c));
            page.openChat(textChat(c), Icon.CHANNEL_TEXT, c.name, true);
            if (!there || !logs.containsKey(id)) {
                reload(c);
            } else if (news.remove(id) != null) {
                draw();
            }
        }
    }

    /** What is known of a log whose chat is open. */
    private static final class Log {
        long oldest;
        long newest;
        boolean more;
        boolean asked = true;
        final List<Map<String, Object>> waiting = new ArrayList<>(); // came while the first part was on its way
    }

    /** Shows the newest part of a log and nothing else. */
    private void reload(Space c) {
        logs.put(c.id, new Log());
        page.clear(textChat(c));
        tell("t", "history", "channel", c.id, "before", 0);
    }

    @Override
    public void older(String chat) {
        world.run(() -> {
            Log log = chat.matches("t\\d{1,9}") ? logs.get(Integer.parseInt(chat.substring(1))) : null;
            if (log != null && log.more && !log.asked) {
                log.asked = true;
                tell("t", "history", "channel", Integer.parseInt(chat.substring(1)), "before", log.oldest);
            }
        });
    }

    private void history(Space c, Map<String, Object> m) {
        String chat = textChat(c);
        Log log = logs.get(c.id);
        long before = Json.big(m, "before");
        if (log == null || !log.asked || before != log.oldest || !page.hasChat(chat)) {
            return; // asked for before it was closed or cleared
        }
        log.asked = false;
        if (!Json.text(m, "problem").isEmpty()) {
            bad(Json.text(m, "problem"));
            return;
        }
        List<Map<String, Object>> all = Json.maps(m, "messages");
        log.more = Json.yes(m, "more");
        List<Post> posts = new ArrayList<>();
        List<ServerPage.Earlier> lines = new ArrayList<>();
        for (Map<String, Object> p : all) {
            long number = Json.big(p, "number");
            log.oldest = log.oldest == 0 ? number : Math.min(log.oldest, number);
            log.newest = Math.max(log.newest, number);
            Guest from = writer(p);
            if (!from.member.isEmpty() && blocks(from)) {
                continue;
            }
            Shared file = file(Json.map(p, "file"));
            String text = Json.text(p, "text") + (file == null ? gone(p) : "");
            posts.add(new Post(number, Json.big(p, "time"), person(from), mine(from), text, file));
            if (file != null) {
                links.put(link(file), file);
            }
            lines.add(new ServerPage.Earlier(Json.big(p, "time"), from.name, callable(line(text, file), from, mine(from))));
        }
        page.earlier(chat, lines);
        if (before == 0 && all.isEmpty()) {
            page.message(chat, "Shadow", true, "Nothing was written here yet.");
        }
        world.post(new ShadowEvent.Log(this, chat, posts, before != 0, log.more));
        List<Map<String, Object>> waiting = List.copyOf(log.waiting);
        log.waiting.clear();
        waiting.forEach(p -> posted(c, p));
        if (news.remove(c.id) != null) {
            draw();
        }
    }

    private Guest writer(Map<String, Object> p) {
        State s = state;
        String member = Json.text(p, "member");
        return s == null || member.isEmpty() ? Guest.absent(p) : s.people.values().stream().filter(g -> g.member.equals(member)).findFirst().orElseGet(() -> Guest.absent(p));
    }

    private boolean mine(Guest from) {
        State s = state;
        return s != null && s.me() != null && !from.member.isEmpty() && from.member.equals(s.me().member);
    }

    private static String gone(Map<String, Object> p) {
        String name = Json.text(Json.map(p, "file"), "name");
        return name.isEmpty() ? "" : (Json.text(p, "text").isEmpty() ? "" : "\n") + CallView.line(name, 120) + " (no longer on the server)";
    }

    private static String textChat(Space c) {
        return "t" + c.id;
    }

    /** A new message in a text channel. While its chat is closed, only their number is shown. */
    private void posted(Space c, Map<String, Object> p) {
        Guest from = writer(p);
        if (!from.member.isEmpty() && blocks(from)) {
            return;
        }
        String chat = textChat(c);
        Log log = page.hasChat(chat) ? logs.get(c.id) : null;
        if (log == null) {
            logs.remove(c.id);
            if (!mine(from)) {
                news.merge(c.id, 1, Integer::sum);
                draw();
            }
        } else if (log.asked && log.newest == 0) {
            log.waiting.add(p);
        } else if (Json.big(p, "number") > log.newest) {
            log.newest = Json.big(p, "number");
            log.oldest = log.oldest == 0 ? log.newest : log.oldest;
            shown(from, chat, mine(from), Json.text(p, "text"), file(Json.map(p, "file")), null);
        }
    }

    private static Shared file(Map<String, Object> f) {
        return !Json.text(f, "id").matches("[A-Za-z0-9_-]{10,40}") ? null : new Shared(Json.text(f, "id"), CallView.line(Json.text(f, "name"), 120), Json.big(f, "size"));
    }

    private void write(String chat, String text) {
        String cut = text.strip();
        if (state == null || state.me() == null) {
            bad("You are not connected, so this was not sent.");
        } else if (cut.codePointCount(0, cut.length()) > Calls.LONGEST) {
            bad("The message is too long.");
        } else if (!cut.isEmpty()) {
            say(chat, cut, null, null);
        }
    }

    /** @param local the file on this computer, if there is one */
    private void say(String chat, String text, Shared file, Path local) {
        State s = state;
        if (s == null || s.me() == null) {
            return;
        }
        if (chat.matches("t\\d{1,9}")) {
            List<Object> m = new ArrayList<>(List.of("t", "chat", "to", "text", "channel", Integer.parseInt(chat.substring(1)), "text", text));
            if (file != null) {
                m.addAll(List.of("file", file.id()));
            }
            tell(m.toArray()); // it comes back to everybody, also to here
            return;
        }
        Guest other = s.people.values().stream().filter(g -> g.chat().equals(chat)).findFirst().orElse(null);
        String to = chat.equals(SERVER) ? "server" : chat.equals(CHANNEL) ? "channel" : "person";
        if (to.equals("person")) {
            Letter letter = new Letter(text, file);
            if (other == null && s.may("chat.offline")) {
                waiting.put(nextUpload, new Waiting(letter, chat, local));
                tell("t", "find", "member", chat.substring(1), "number", nextUpload++);
            } else if (other == null) {
                bad("This person is not here any more.");
            } else {
                try {
                    tell("t", "chat", "to", to, "who", other.id, "sealed", Sealed.seal(identity, other.card, other.member, letter.write()));
                    if (s.may("chat.private")) {
                        shown(s.me(), chat, true, text, file, local);
                    }
                } catch (IOException e) {
                    bad(e.getMessage());
                }
            }
            return;
        }
        ChannelKey.Veil.Now c = cover;
        if (to.equals("channel") && c.secret()) {
            if (c.key() == null) {
                bad("This channel is encrypted. Enter its password first.");
                unlock();
                return;
            }
            try {
                tell("t", "chat", "to", to, "sealed", c.key().sealText(c.me(), new Letter(text, file).write()));
                if (s.may("chat.channel", channel(s, s.me().channel))) {
                    shown(s.me(), chat, true, text, file, local);
                }
            } catch (java.security.GeneralSecurityException e) {
                bad("The message could not be encrypted.");
            }
            return;
        }
        if (file != null && !file.key().isEmpty()) {
            bad("\"" + file.name() + "\" was not sent: you have left the encrypted channel in the meantime.");
            return;
        }
        List<Object> m = new ArrayList<>(List.of("t", "chat", "to", to, "text", text));
        if (file != null) {
            m.addAll(List.of("file", file.id()));
        }
        tell(m.toArray());
        if (s.may(to.equals("server") ? "chat.server" : "chat.channel", channel(s, s.me().channel))) {
            shown(s.me(), chat, true, text, file, local);
        }
    }

    /** A private message came. @param when empty if it is from now */
    private void letter(Guest from, String sealed, String when) {
        if (sealed.length() < 43 || !opened.add(sealed.substring(0, 43))) { // each has a key of its own at the start
            return;
        }
        try {
            Letter l = Letter.read(Sealed.open(identity, from.card, from.member, sealed));
            shown(from, from.chat(), false, (when.isEmpty() ? "" : "(" + when + ") ") + l.text, l.file, null);
        } catch (IOException | IllegalArgumentException e) {
            bad("A message from \"" + from.name + "\" could not be decrypted.");
        }
        noise("CHAT_RECEIVED_MESSAGE_CLIENT");
    }

    /** A message in an encrypted channel. */
    private void sealed(Guest from, String sealed) {
        ChannelKey key = cover.key();
        if (key == null || sealed.length() < 16 || !opened.add("c" + sealed.substring(0, 16))) { // what is sent twice is shown once
            return;
        }
        try {
            Letter l = Letter.read(key.openText(from.member, sealed));
            shown(from, CHANNEL, false, l.text, l.file, null);
        } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
            bad("A message from \"" + from.name + "\" could not be decrypted.");
        }
    }

    // ---- channels that encrypt

    private void cover(ChannelKey.Veil.Now now) {
        cover = now;
        ChannelKey.Veil v = veil;
        if (v != null) {
            v.now(now);
        }
    }

    /** Whether everything in the channel of now has to be encrypted, and with what. */
    private void covered(State old, State now) {
        Guest me = now.me();
        Space c = me == null ? null : channel(now, me.channel);
        if (c == null) {
            return;
        }
        if (entering == c.id) {
            entering = 0;
        } else if (entering != 0) {
            return; // already covered for the next channel
        }
        boolean moved = old == null || old.me() == null || old.me().channel != c.id;
        unlocking = moved && unlocking != c.id ? 0 : unlocking;
        if (c.salt.isEmpty() && sealedIn == c.id && (cover.key() != null || agreeing)) {
            // it was encrypted until now: nothing goes out in the open without the user knowing
            if (!agreeing) {
                agreeing = true;
                cover(new ChannelKey.Veil.Now(true, null, me.member));
                ask("The channel \"" + c.title() + "\" is not encrypted any more\nThe server could hear and read what happens in it. Nobody hears you until you agree.", "Go On", List.of(), a -> {
                    if (sealedIn == c.id) {
                        sealedIn = 0;
                        agreeing = false;
                        State s = state;
                        if (s != null) {
                            covered(s, s);
                        }
                    }
                });
            }
            return;
        }
        agreeing = false;
        if (c.salt.isEmpty()) {
            sealedIn = 0;
            cover(new ChannelKey.Veil.Now(false, null, me.member));
            return;
        }
        ChannelKey key = keys.get(c.salt);
        boolean fresh = moved || cover.key() != key || sealedIn != c.id;
        sealedIn = c.id;
        cover(new ChannelKey.Veil.Now(true, key, me.member));
        if (key != null && me.keyless) {
            tell("t", "unlock", "channel", c.id, "password", key.word());
        }
        if (fresh && key != null) {
            page.event(Tone.GOOD, "\"" + c.title() + "\" is encrypted with its password. The server cannot hear or read what happens here.");
        } else if (fresh && unlocking != c.id) {
            unlock();
        }
    }

    /** The user is in an encrypted channel without its password, for example because somebody has moved them. */
    private void unlock() {
        State s = state;
        Space c = s == null || s.me() == null ? null : channel(s, s.me().channel);
        if (c == null || c.salt.isEmpty()) {
            return;
        }
        unlocking = c.id;
        page.event(Tone.NORMAL, "\"" + c.title() + "\" is encrypted. Without its password you hear nothing here, and nobody hears you.");
        ask("The channel \"" + c.title() + "\" is encrypted\nWithout its password you hear nothing here, and nobody hears you.", "Unlock", List.of(new Question.Field("Password", "", true)),
                a -> key(a.get(0), c.salt, k -> tell("t", "unlock", "channel", c.id, "password", k.word())));
    }

    /** Makes the key; it is kept once the server says that the word is right. */
    private void key(String password, String salt, Consumer<ChannelKey> then) {
        world.background(() -> {
            try {
                ChannelKey k = new ChannelKey(password, salt);
                world.run(() -> {
                    tried.put(salt, k);
                    then.accept(k);
                });
            } catch (java.security.GeneralSecurityException e) {
                bad("The key could not be made: " + e.getMessage());
            }
        });
    }

    /** The server did not let the user in. */
    private void stay(int channel) {
        State s = state;
        if (entering == channel) {
            entering = 0;
            if (s != null) {
                covered(s, s);
            }
        }
    }

    /** The word for this channel was right, or not. */
    private void unlocked(int channel, boolean good) {
        State s = state;
        Space c = s == null ? null : channel(s, channel);
        ChannelKey k = c == null ? null : tried.remove(c.salt);
        unlocking = 0;
        if (good && k != null) {
            keys.put(c.salt, k);
        } else if (!good && c != null) {
            keys.remove(c.salt);
            bad("The password of the channel is wrong.");
        }
        if (!good && entering == channel) {
            stay(channel);
        } else if (s != null) {
            covered(s, s);
        }
    }

    private String line(String text, Shared file) {
        return file == null ? text : (text.isEmpty() ? "" : text + "\n") + file.name() + " (" + size(file.size()) + ")  " + link(file);
    }

    /** Whoever clicks on shadow://callme calls the writer, and nobody else. */
    private static String callable(String line, Guest from, boolean own) {
        return CALL_ME.matcher(line).replaceAll("shadow://callme" + (own ? "" : "/" + from.id));
    }

    /** A message goes into the chat, and to other modules. */
    private void shown(Guest from, String chat, boolean own, String text, Shared file, Path local) {
        if (!own && chat.startsWith("p")) {
            page.openChat(chat, Icon.SILENT, from.name, false);
        }
        String link = file == null ? "" : link(file);
        page.message(chat, from.name, own, callable(line(text, file), from, own));
        noise((own ? "CHAT_SENT_MESSAGE_" : "CHAT_RECEIVED_MESSAGE_") + (chat.equals(SERVER) ? "SERVER" : chat.equals(CHANNEL) || chat.startsWith("t") ? "CHANNEL" : "CLIENT"));
        if (file != null) {
            links.put(link, file);
            if (Pictures.is(file.name()) && world.showsPictures() && file.size() <= 15_000_000) {
                picture(chat, file, local, link);
            }
        }
        world.post(new ShadowEvent.Message(this, person(from), chat, own, text, file));
    }

    private void picture(String chat, Shared file, Path local, String link) {
        world.background(() -> {
            Path got = world.folder().resolve(file.id());
            try {
                if (local == null) {
                    load(file, got, p -> { });
                }
                Path small = Pictures.small(local == null ? got : local, world.folder().resolve(file.id() + ".png"), 320, 220, Long.MAX_VALUE);
                world.run(() -> {
                    if (!gone) {
                        page.picture(chat, small, link);
                    }
                });
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                // the link is there
            } finally {
                got.toFile().delete();
            }
        });
    }

    // ---- files

    private static String size(long bytes) {
        return bytes < 1000 ? bytes + " B" : bytes < 999_500 ? Math.round(bytes / 1e3) + " KB" : String.format(Locale.ROOT, "%.1f MB", bytes / 1e6);
    }

    /** For the certificate of now. */
    private synchronized Web web() throws IOException {
        if (web == null) {
            web = new Web(login.address(), world.known(login.address()));
        }
        return web;
    }

    private synchronized void closeWeb() {
        if (web != null) {
            web.close();
            web = null;
        }
    }

    private void send(String chat, List<Path> files) {
        for (Path f : files) {
            prepare(new Upload(f, f.getFileName().toString(), chat, p -> { }, new CompletableFuture<>()));
        }
    }

    /** Slow. */
    private void load(Shared file, Path to, DoubleConsumer progress) throws IOException {
        if (file.key().isEmpty()) {
            web().get("/files/" + file.id() + "/x", to, file.size(), progress);
            return;
        }
        Path sealed = world.folder().resolve("sealed-" + System.nanoTime());
        try {
            web().get("/files/" + file.id() + "/x", sealed, Sealed.sealedSize(file.size()), progress);
            Sealed.open(Identity.bytes(file.key()), sealed, to);
        } finally {
            sealed.toFile().delete();
        }
    }

    /** A file for one person is encrypted first; the server does not even learn its name. */
    private void prepare(Upload u) {
        if (u.chat == null || !u.chat.startsWith("p") && !(u.chat.equals(CHANNEL) && cover.secret()) || !Files.isRegularFile(u.file)) {
            upload(u);
            return;
        }
        world.background(() -> {
            Path sealed = world.folder().resolve("sealed-" + System.nanoTime());
            byte[] key = Sealed.random(32);
            try {
                Sealed.seal(key, u.file, sealed);
                world.run(() -> upload(new Upload(u.file, u.name, u.chat, u.progress, u.done, sealed, Identity.text(key))));
            } catch (IOException | RuntimeException e) {
                sealed.toFile().delete();
                bad("\"" + u.name + "\" was not sent. " + e.getMessage());
                u.done.completeExceptionally(e);
            }
        });
    }

    private void upload(Upload u) {
        long size = Files.isRegularFile(u.body()) ? u.body().toFile().length() : 0;
        int number = nextUpload++;
        uploads.put(number, u);
        if (state == null) {
            failed(number, "You are not connected.");
        } else if (Files.isDirectory(u.file)) {
            failed(number, "Folders cannot be sent. Pack it into a ZIP file first.");
        } else {
            tell("t", "upload", "number", number, "name", u.sealed != null ? "encrypted" : u.chat == null && u.name.startsWith(Upload.SOUND) ? u.name.substring(Upload.SOUND.length()) : u.name, "size", size, "avatar", u.chat == null && u.name.equals(Upload.AVATAR), "banner", u.chat == null && u.name.equals(Upload.BANNER), "sound", u.chat == null && u.name.startsWith(Upload.SOUND),
                    "icon", u.chat == null && u.name.startsWith(Upload.ICON) ? Integer.parseInt(u.name.substring(Upload.ICON.length())) : 0,
                    "room", u.chat == null && u.name.startsWith(Upload.ROOM) ? Integer.parseInt(u.name.substring(Upload.ROOM.length())) : 0);
        }
    }

    private void failed(int number, String why) {
        Upload u = uploads.remove(number);
        if (u != null) {
            u.end();
            bad((u.chat == null ? "The " + u.name.replaceAll(" .*", "") : "\"" + u.name + "\"") + " was not sent. " + why);
            u.done.completeExceptionally(new IOException(why));
        }
    }

    private void bring(int number, Upload u, String word) {
        if (!word.matches("[A-Za-z0-9_-]{10,60}")) {
            return;
        }
        if (u.chat != null && u.file.toFile().length() > 1_000_000) {
            page.event(Tone.NORMAL, "Sending \"" + u.name + "\"...");
        }
        world.background(() -> {
            try {
                web().bring(word, u.body(), u.progress);
            } catch (IOException | RuntimeException e) {
                world.run(() -> failed(number, String.valueOf(e.getMessage())));
            }
        });
    }

    Address address() {
        return login.address();
    }

    private static final java.util.regex.Pattern CALL_ME = java.util.regex.Pattern.compile("(?i)shadow://callme(?![\\w.-])[^\\s<>\"]*");

    /** A browser would warn of a certificate that the server made itself, so its files are saved here. */
    private boolean link(String address) {
        if (address.regionMatches(true, 0, "shadow://", 0, 9)) {
            world.run(() -> {
                State s = state;
                Guest g = s == null || !address.matches("(?i)shadow://callme/\\d{1,9}") ? null : s.people.get(Integer.parseInt(address.substring(16)));
                world.follow(address, g != null && g.confirmed ? g.teamSpeak : "");
            });
            return true;
        }
        Shared file = links.get(address);
        if (file == null || file.key().isEmpty() && world.known(login.address()).equals(Trust.SIGNED)) {
            return false;
        }
        Path got = world.folder().resolve(file.id() + "-" + System.nanoTime());
        page.event(Tone.NORMAL, "Getting \"" + file.name() + "\"...");
        fetch(file, got, p -> { }).whenComplete((path, e) -> {
            try {
                if (e != null) {
                    bad("\"" + file.name() + "\" could not be loaded. " + e.getMessage());
                } else {
                    world.keep(got, file.name()).ifPresentOrElse(name -> page.event(Tone.GOOD, "Saved as \"" + name + "\""),
                            () -> bad("The module Send Files is needed to save files."));
                }
            } catch (IOException x) {
                bad("\"" + file.name() + "\" could not be saved. " + x.getMessage());
            } finally {
                got.toFile().delete();
            }
        });
        return true;
    }

    // ---- avatars

    private void avatars(State s) {
        for (Guest g : s.people.values()) {
            if (!blocks(g)) {
                get(g.avatar, 200, 200);
            }
        }
        get(s.banner, WIDE, HIGH);
        s.groups.forEach(g -> get(g.icon, 32, 32));
        s.channels.forEach(c -> get(c.icon, 32, 32));
        page.setBanner(avatars.get(s.banner), s.bannerLink);
    }

    private void get(String id, int wide, int high) {
        if (!id.matches("[A-Za-z0-9_-]{10,40}") || avatars.containsKey(id) || !fetching.add(id)) {
            return;
        }
        world.background(() -> {
            Path got = world.folder().resolve(id);
            try {
                web().get("/avatars/" + id, got, 1_000_000, p -> { });
                avatars.put(id, Pictures.small(got, world.folder().resolve(id + ".png"), wide, high, Long.MAX_VALUE));
                world.run(() -> {
                    State s = state;
                    if (s != null && !gone) {
                        page.setBanner(avatars.get(s.banner), s.bannerLink);
                    }
                    RanksView r = ranks;
                    if (r != null) {
                        r.pictures();
                    }
                    draw();
                });
            } catch (IOException | RuntimeException e) {
                // then without; it is not asked for again
            } finally {
                got.toFile().delete();
            }
        });
    }

    private void setPicture(Path file, String kind, int wide, int high) {
        world.background(() -> {
            try {
                Path small = Pictures.small(file, world.folder().resolve("own-" + System.nanoTime() + ".png"), wide, high, 200_000);
                world.run(() -> upload(Upload.picture(small, kind)));
            } catch (IOException | RuntimeException e) {
                bad("This " + kind.replaceAll(" .*", "") + " cannot be used. " + e.getMessage());
            }
        });
    }

    private void setAvatar(Path file) {
        setPicture(file, Upload.AVATAR, 300, 300);
    }

    private boolean blocks(Guest g) {
        return world.blocks(g.member, g.teamSpeak);
    }

    private void status() {
        page.setMuted(muted(), deaf);
        tell("t", "status", "muted", muted(), "deaf", deaf, "away", away != null, "awayText", away == null ? "" : away);
    }

    void mute(boolean value) {
        muted = value;
        if (!value && idle) {
            world.speak(this); // comes back through idle()
            return;
        }
        Voice v = voice;
        if (v != null) {
            v.mute(muted() || elsewhere);
        }
        noise(value ? "SOUND_CAPTURE_MUTED" : "SOUND_CAPTURE_UNMUTED");
        status();
    }

    boolean muted() {
        return muted || idle;
    }

    /** Whether the microphone is on another server; for those here that is as if it were muted. */
    void idle(boolean value) {
        if (idle != value) {
            idle = value;
            Voice v = voice;
            if (v != null) {
                v.mute(muted() || elsewhere);
            }
            if (!value) {
                noise("SOUND_CAPTURE_UNMUTED");
            }
            status();
        }
    }

    void needed(double value) {
        Voice v = voice;
        if (v != null) {
            v.needed(value);
        }
    }

    private void deafen(boolean value) {
        if (value) {
            noise("SOUND_PLAYBACK_MUTED");
        }
        deaf = value;
        Voice v = voice;
        if (v != null) {
            v.volume(deaf ? 0 : 1);
        }
        noise("SOUND_PLAYBACK_UNMUTED");
        status();
    }

    /** While the user talks in a private call, the people here do not hear them. */
    void elsewhere(boolean value) {
        elsewhere = value;
        Voice v = voice;
        if (v != null) {
            v.mute(muted() || elsewhere);
        }
    }

    private void join(int channel) {
        State s = state;
        Space c = s == null ? null : channel(s, channel);
        if (c == null || s.me() == null || s.me().channel == channel) {
            return;
        }
        wanted = channel;
        if (!c.salt.isEmpty()) {
            ChannelKey known = keys.get(c.salt);
            if (known != null) {
                into(c, known);
                return;
            }
            boolean free = s.may("channel.join.locked", c);
            ask("The channel \"" + c.title() + "\" is encrypted with a password." + (free ? "\nYou may enter without it (leave it empty), but then you hear nothing, and nobody hears you." : ""), "Switch",
                    List.of(new Question.Field("Password", "", true)), a -> {
                        if (a.get(0).isEmpty() && free) {
                            unlocking = c.id; // no need to ask again
                            into(c, null);
                        } else {
                            key(a.get(0), c.salt, k -> into(c, k));
                        }
                    });
        } else if (c.locked && !s.may("channel.join.locked", c)) {
            // never send a password as it is: a server could ask for it only to read an encrypted channel
            bad("The password of \"" + c.title() + "\" is from an older version. Somebody who may edit the channel has to set it again.");
        } else {
            tell("t", "join", "channel", channel);
        }
    }

    /** From here on nothing goes out in the open, though the server may need a moment until the user is there. */
    private void into(Space c, ChannelKey key) {
        entering = c.id;
        cover(new ChannelKey.Veil.Now(true, key, cover.me()));
        world.after(3, () -> stay(c.id));
        tell("t", "join", "channel", c.id, "password", key == null ? "" : key.word());
    }

    /** With the mouse, as in TeamSpeak. */
    private void drag(String from, String to) {
        State s = state;
        if (s == null || s.me() == null || !from.matches("[cp]\\d+")) {
            return;
        }
        int what = Integer.parseInt(from.substring(1));
        int where = to.matches("[cp]\\d+") ? Integer.parseInt(to.substring(1)) : 0;
        if (from.startsWith("p")) {
            int channel = to.startsWith("p") && s.people.containsKey(where) ? s.people.get(where).channel : to.startsWith("c") ? where : 0;
            if (channel != 0 && what == s.you) {
                join(channel);
            } else if (channel != 0) {
                tell("t", "move", "who", what, "channel", channel);
            }
        } else if (to.startsWith("c")) {
            tell("t", "channelPlace", "channel", what, "after", where);
        } else if (to.equals("server")) {
            tell("t", "channelPlace", "channel", what, "after", 0, "parent", 0);
        }
    }

    private static Space channel(State s, int id) {
        return s.channels.stream().filter(c -> c.id == id).findFirst().orElse(null);
    }

    // ---- the tree

    /** Ten times a second. */
    void look() {
        State s = state;
        Voice v = voice;
        if (s == null || v == null) {
            return;
        }
        for (Guest g : s.people.values()) {
            boolean loud = g.id == s.you ? v.mine() > 0 && !muted : v.level(g.id) > 0.002;
            int left = loud ? HOLD : Math.max(0, talks.getOrDefault(g.id, 0) - 1);
            talks.put(g.id, left);
            if (left > 0 ? talking.add(g.id) : talking.remove(g.id)) {
                world.post(new ShadowEvent.Talking(this, person(g)));
            }
        }
        talks.keySet().retainAll(s.people.keySet());
        talking.retainAll(s.people.keySet());
        if (++ticks == 20 && !v.hasMicrophone()) {
            bad("No microphone was found. The others cannot hear you.");
        }
        if (ticks == 20 && !v.hasSpeaker()) {
            bad("No speakers were found. You cannot hear the others.");
        }
        draw();
    }

    private void draw() {
        State s = state;
        List<Row> now = new ArrayList<>();
        if (s != null) {
            Remote r = remote;
            now.add(new Row("server", 0, Icon.SERVER, s.name, false, details("Address", "shadow://" + login.address(), "Version", s.version, "Uptime", time(s.started), "", "",
                    "Current Clients", many(s.people.size(), s.slots), "Current Channels", s.channels.size(), "Audio Codec", codec(s),
                    "Sound", r != null && r.overUdp() ? "UDP" : "Over the connection (UDP does not get through)")));
            channels(s, 0, 1, now);
        }
        if (!now.equals(rows)) {
            rows = now;
            page.setRows(now);
        }
    }

    private void channels(State s, int parent, int depth, List<Row> into) {
        for (Space c : s.channels) {
            if (c.parent != parent || depth > 12) {
                continue;
            }
            List<Guest> in = s.people.values().stream().filter(g -> g.channel == c.id).sorted(Comparator.comparing(g -> g.name.toLowerCase(Locale.ROOT))).toList();
            Icon look = c.spacer() ? Icon.SPACER : c.text ? Icon.CHANNEL_TEXT : c.limit > 0 && in.size() >= c.limit ? Icon.CHANNEL_FULL : c.locked ? Icon.CHANNEL_LOCKED : Icon.CHANNEL;
            String kind = c.spacer() ? "" : String.join(", ", java.util.stream.Stream.of(c.temporary ? "Temporary" : "Permanent", c.main ? "Default" : "", c.text ? "Only text" : "", c.locked ? "Password" : "").filter(x -> !x.isEmpty()).toList());
            into.add(new Row("c" + c.id, depth, look, c.name + (news.containsKey(c.id) ? "  (" + news.get(c.id) + " new)" : ""), false, details("Topic", c.topic, "Audio Codec", c.text || c.spacer() ? "" : codec(s), "Properties", kind,
                    "Current Clients", c.text || c.spacer() ? "" : c.hidden ? "Not visible to you" : many(in.size(), c.limit), "Moderated", c.moderated ? "Yes" : "", "", "",
                    "Owner", c.owner, "Needed Rank", ranks(c), "Encryption", c.salt.isEmpty() ? "" : "With the password: the server cannot hear or read it", "Description", c.secret ? "Not visible to you" : ""),
                    null, c.description, avatars.get(c.icon) == null ? List.of() : List.of(avatars.get(c.icon))));
            for (Guest g : in) {
                boolean me = g.id == s.you;
                Icon icon = g.away ? Icon.AWAY : g.deaf ? Icon.SPEAKERS_MUTED : g.muted ? Icon.MICROPHONE_MUTED : talks.getOrDefault(g.id, 0) > 0 ? Icon.TALKING : Icon.SILENT;
                String text = (g.prefix.isEmpty() ? "" : g.prefix + " ") + g.name + (g.awayText.isEmpty() ? "" : " [" + g.awayText + "]") + (g.asks ? "  (would like to talk)" : "");
                List<Detail> about = details("Version", g.client, "Online Since", time(g.since), "Description", g.about,
                        "Volume Modifier", me ? "" : blocks(g) ? "Blocked by you" : quiet.contains(g.member) ? "Muted by you" : volumes.getOrDefault(g.member, 1.0) == 1 ? "" : Math.round(volumes.get(g.member) * 100) + " %",
                        "Talk Power", g.talk ? "Granted for this channel" : "", "Quiet", g.quiet ? "Would like not to be disturbed" : "", "Encryption", g.keyless ? "Has not entered the password of the channel: hears nothing" : "",
                        "TeamSpeak Identity", g.teamSpeak.isEmpty() ? "" : g.teamSpeak + (g.confirmed ? " (confirmed)" : " (not confirmed)"),
                        "Groups From Before", g.expected.isEmpty() ? "" : g.expected + " (once the identity is confirmed)");
                about.add(Detail.list("Server Groups", lines(s.groups.stream().filter(x -> x.everybody ? g.groups.isEmpty() : g.groups.contains(x.id)))));
                if (g.room != 0) {
                    about.add(Detail.list("Channel Group", lines(s.groups.stream().filter(x -> x.id == g.room))));
                }
                List<Line> signs = new ArrayList<>();
                if (g.muted) {
                    signs.add(new Line(null, "input_muted", "Microphone Muted"));
                }
                if (g.deaf) {
                    signs.add(new Line(null, "output_muted", "Speakers Muted"));
                }
                if (g.away) {
                    signs.add(new Line(null, "away", "Away" + (g.awayText.isEmpty() ? "" : ": " + g.awayText)));
                }
                if (!signs.isEmpty()) {
                    about.add(Detail.GAP);
                    about.add(Detail.list("", signs));
                }
                into.add(new Row("p" + g.id, depth + 1, icon, text, me, about, blocks(g) ? null : avatars.get(g.avatar), "", icons(s, g)));
            }
            channels(s, c.id, depth + 1, into);
        }
    }

    private static String ranks(Space c) {
        return String.join(", ", java.util.stream.IntStream.range(0, RANKS.length).filter(i -> c.ranks.get(i) > 0).mapToObj(i -> RANKED[i] + ": " + c.ranks.get(i)).toList());
    }

    private static String codec(State s) {
        return s.opus ? "Opus" : "ADPCM";
    }

    private static String many(int here, int most) {
        return here + " / " + (most > 0 ? most : "Unlimited");
    }

    /** Since then. Minutes are enough, else the text would change all the time. */
    private static String time(long since) {
        long minutes = since <= 0 ? -1 : Math.max(0, (System.currentTimeMillis() - since) / 60_000);
        return minutes < 0 ? "" : minutes == 0 ? "Less than a minute" : InfoView.time(minutes * 60).replace(" 0 s", "");
    }

    private List<Line> lines(java.util.stream.Stream<Group> groups) {
        return groups.map(x -> new Line(avatars.get(x.icon), "", x.name)).toList();
    }

    private static String groupName(State s, int id) {
        return s.groups.stream().filter(x -> x.id == id).map(Group::name).findFirst().orElse("");
    }

    /** Those of all groups, that of the channel first, then the highest first; that of everybody only for people without another group. */
    private List<Path> icons(State s, Guest g) {
        return java.util.stream.Stream.concat(signs.values().stream().map(of -> of.get(g.id)),
                java.util.stream.Stream.concat(s.groups.stream().filter(x -> x.id == g.room),
                        s.groups.stream().filter(x -> x.everybody ? g.groups.isEmpty() : g.groups.contains(x.id))).map(x -> avatars.get(x.icon))).filter(java.util.Objects::nonNull).toList();
    }

    private static final Set<String> IMPORTANT = Set.of("Moderated", "Volume Modifier");

    /** The same with colours as in TeamSpeak; two empty ones are a gap, unless nothing follows. */
    private static List<Detail> details(Object... pairs) {
        List<Detail> all = new ArrayList<>();
        boolean gap = false;
        for (int i = 0; i < pairs.length; i += 2) {
            String name = pairs[i].toString();
            String value = pairs[i + 1].toString();
            if (name.isEmpty()) {
                gap = !all.isEmpty();
            } else if (!value.isEmpty()) {
                if (gap) {
                    all.add(Detail.GAP);
                    gap = false;
                }
                all.add(Detail.of(name, value, name.equals("Properties") ? Mark.HIGHLIGHT : IMPORTANT.contains(name) ? Mark.IMPORTANT : Mark.NORMAL));
            }
        }
        return all;
    }

    /** Names and values in turns; empty values are left out. */
    private static Map<String, String> ordered(Object... pairs) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            if (!pairs[i + 1].toString().isEmpty()) {
                m.put(pairs[i].toString(), pairs[i + 1].toString());
            }
        }
        return m;
    }

    // ---- the menus, on TeamSpeak's thread

    /** TeamSpeak's own, by their names in its icon pack. */
    private static final Map<String, String> ICONS = Map.ofEntries(Map.entry("Reconnect", "connect"), Map.entry("Disconnect", "disconnect"), Map.entry("Disconnect and Close", "disconnect"),
            Map.entry("Activate Microphone", "activate_microphone"), Map.entry("Mute Microphone", "input_muted"), Map.entry("Mute Speakers", "output_muted"), Map.entry("Switch to Channel", "channel_switch"), Map.entry("Join Channel of Client", "channel_switch"),
            Map.entry("Open Text Chat", "new_chat"), Map.entry("Message to Everybody", "new_chat"), Map.entry("Offline Message", "message_outgoing"), Map.entry("Send File", "filetransfer"),
            Map.entry("Enter Password", "channel_private"), Map.entry("Create Channel", "channel_create"), Map.entry("Create Sub-Channel", "channel_create_sub"), Map.entry("Create Spacer", "channel_create"),
            Map.entry("Edit Channel", "channel_edit"), Map.entry("Delete Channel", "channel_delete"), Map.entry("Clear Log", "delete"), Map.entry("Edit Virtual Server", "virtualserver_edit"),
            Map.entry("Change Slots", "virtualserver_edit"), Map.entry("Start Tunnel", "connect"), Map.entry("Tunnel", "connect"), Map.entry("Stop Tunnel", "disconnect"), Map.entry("Copy Link", "copy"), Map.entry("Groups and Permissions", "permissions_server_groups"), Map.entry("Permissions", "permissions_clients"),
            Map.entry("Set Server Group", "permissions_server_groups"), Map.entry("Set Channel Group", "permissions_channel_groups"), Map.entry("Lift a Ban", "ban_list"),
            Map.entry("Poke Client", "poke"), Map.entry("Client Connection Info", "info"), Map.entry("Change Volume", "volume"), Map.entry("Mute Client", "input_muted_local"),
            Map.entry("Block Client", "add_foe"), Map.entry("Make a Complaint", "send_complaint"), Map.entry("Warn Client", "warning"), Map.entry("Kick Client from Channel", "kick_from_channel"),
            Map.entry("Kick Client from Server", "kick_from_server"), Map.entry("Ban Client", "ban_client"), Map.entry("Change Description", "edit"), Map.entry("Change Nickname", "change_nickname"),
            Map.entry("Set Avatar", "upload_avatar"), Map.entry("Avatar", "upload_avatar"), Map.entry("Delete Avatar", "delete_avatar"), Map.entry("Use Privilege Key", "token"),
            Map.entry("Set Away", "away"), Map.entry("Set Online", "away"), Map.entry("Request Talk Power", "request_talk_power"), Map.entry("Cancel Talk Power Request", "request_talk_power_cancel"),
            Map.entry("Grant Talk Power", "is_talker"), Map.entry("Revoke Talk Power", "revoke_talker"));

    private Item item(String text, Runnable action) {
        return Item.of(text, () -> world.run(action)).icon(ICONS.getOrDefault(text, ""));
    }

    private Item check(String text, boolean on, Runnable action) {
        return Item.check(text, on, () -> world.run(action)).icon(ICONS.getOrDefault(text, ""));
    }

    private static Item sub(String text, List<Item> more) {
        return Item.menu(text, more).icon(ICONS.getOrDefault(text, ""));
    }

    List<Item> menu(String row) {
        State s = state;
        if (s == null || s.me() == null) {
            Item first = leaving ? item("Reconnect", this::again) : item("Cancel", this::leave);
            return row.equals(ServerPage.TAB) ? List.of(first) : List.of(first, item("Close", this::close));
        }
        if (row.equals(ServerPage.TAB)) {
            if (idle) {
                return List.of(item("Activate Microphone", () -> mute(false)), check("Mute Speakers", deaf, () -> deafen(!deaf)), Item.LINE, item("Disconnect", this::leave));
            }
            return List.of(check("Mute Microphone", muted(), () -> mute(!muted())), check("Mute Speakers", deaf, () -> deafen(!deaf)), Item.LINE, item("Disconnect", this::leave));
        }
        int number = row.matches("[cp]\\d+") ? Integer.parseInt(row.substring(1)) : 0;
        if (row.startsWith("c") && channel(s, number) != null) {
            return channelMenu(s, channel(s, number));
        }
        if (row.startsWith("p") && s.people.containsKey(number)) {
            return number == s.you ? myMenu(s) : personMenu(s, s.people.get(number));
        }
        return serverMenu(s);
    }

    private List<Item> channelMenu(State s, Space c) {
        List<Item> all = new ArrayList<>();
        boolean here = s.me().channel == c.id;
        if (!c.spacer()) {
            all.add(item(c.text ? "Open Text Chat" : "Switch to Channel", () -> enter(c.id)));
        }
        if (here && cover.secret() && cover.key() == null && !c.salt.isEmpty()) {
            all.add(item("Enter Password", this::unlock));
        }
        if (here && largestFile() > 0) {
            all.add(item("Send File", () -> world.choose(false, files -> send(CHANNEL, files))));
        }
        channels().stream().filter(x -> x.id() == c.id).findFirst().ifPresent(x -> channelEntries.forEach(f -> all.addAll(f.apply(x))));
        all.add(Item.LINE);
        if (s.may("channel.edit", c)) {
            all.add(item("Edit Channel", () -> edit(c, c.parent)));
        }
        if (s.may("channel.delete", c)) {
            boolean people = s.people.values().stream().anyMatch(g -> g.channel == c.id);
            all.add(item("Delete Channel", () -> ask("Do you really want to delete this channel?\n\"" + c.title() + "\" and those below it."
                    + (people ? " There are clients inside this channel, they go to the default channel." : ""), "Delete", List.of(), a -> tell("t", "channelDelete", "channel", c.id))));
        }
        all.add(Item.LINE);
        if (creates(s, c)) {
            if (!c.spacer()) {
                all.add(item("Create Sub-Channel", () -> edit(null, c.id)));
            }
            all.add(item("Create Channel", () -> edit(null, c.parent)));
        }
        if (c.parent == 0 && s.may("channel.create.permanent")) {
            all.add(item("Create Spacer", () -> spacer(s, c.id)));
        }
        all.add(Item.LINE);
        if (c.text && s.may("channel.clear", c)) {
            all.add(item("Clear Log", () -> ask("Clear the log of \"" + c.title() + "\"?\nEverything written there is deleted for everybody.", "Clear", List.of(),
                    a -> tell("t", "clear", "channel", c.id))));
        }
        if (s.may("channel.edit", c) && !c.spacer()) {
            Item upload = item("Upload Icon", () -> world.choose(true, files -> setPicture(files.get(0), Upload.ROOM + c.id, 32, 32)));
            all.add(sub("Channel Icon", c.icon.isEmpty() ? List.of(upload) : List.of(upload, item("Remove Icon", () -> tell("t", "channelIconDelete", "channel", c.id)))));
        }
        return all;
    }

    private static final String TEXT = "Text, ";

    /** Something between the channels; the name says how it looks. */
    private void spacer(State s, int after) {
        ask("Create Spacer\nA line or a text between the channels.", "Create", List.of(
                Question.Field.choice("Spacer Type", TEXT + "centred", List.of(TEXT + "centred", TEXT + "left", TEXT + "right", TEXT + "repeated", "Solid line", "Dash line", "Dot line", "Dash dot line", "Dash dot dot line")),
                new Question.Field("Text", "", false)), a -> {
                    int n = 0;
                    State now = state == null ? s : state;
                    String kind = switch (a.get(0)) {
                        case TEXT + "left" -> "l";
                        case TEXT + "right" -> "r";
                        case TEXT + "repeated" -> "*";
                        case TEXT + "centred" -> "c";
                        default -> "";
                    };
                    String text = switch (a.get(0)) {
                        case "Solid line" -> "___";
                        case "Dash line" -> "---";
                        case "Dot line" -> "...";
                        case "Dash dot line" -> "-.-";
                        case "Dash dot dot line" -> "-..";
                        default -> a.get(1).strip();
                    };
                    String name;
                    do { // each name only once
                        name = "[" + kind + "spacer" + n++ + "]" + text;
                    } while (taken(now, name));
                    tell("t", "channel", "name", name, "parent", 0, "after", after);
                });
    }

    private static boolean taken(State s, String name) {
        return s.channels.stream().anyMatch(c -> c.parent == 0 && c.name.equalsIgnoreCase(name));
    }

    private static boolean creates(State s, Space c) {
        return s.may("channel.create.permanent", c) || s.may("channel.create.temporary", c);
    }

    static final String TYPE = "Channel Type";
    static final String MOST = "Max Users";
    static final String LOCKED = "New Password (- for none)";
    static final String NEEDED = "Needed Rank: ";
    static final String TALK = NEEDED + "Talk";
    static final List<String> TYPES = List.of("Temporary", "Permanent", "Permanent, only text");
    private static final String FIRST = "(the first one)";

    /** As TeamSpeak's window for channels. The answers come in the order of the fields. */
    private void edit(Space c, int parent) {
        State now = state;
        if (now == null) {
            return;
        }
        boolean lasting = now.may("channel.create.permanent", channel(now, parent));
        boolean all = lasting && (c == null || now.may("channel.edit"));
        boolean ranks = c != null || lasting;
        List<Space> beside = now.channels.stream().filter(x -> x.parent == parent && (c == null || x.id != c.id) && !x.temporary).toList();
        Map<String, Integer> places = new LinkedHashMap<>(Map.of(FIRST, 0));
        String after = FIRST;
        for (Space x : now.channels) {
            if (c != null && x.id == c.id) {
                break;
            }
            if (beside.contains(x)) {
                String name = x.title();
                while (places.containsKey(name)) {
                    name += " ";
                }
                places.put(name, x.id);
                after = name;
            }
        }
        beside.stream().filter(x -> !places.containsValue(x.id)).forEach(x -> {
            String name = x.title();
            while (places.containsKey(name)) {
                name += " ";
            }
            places.put(name, x.id);
        });
        String before = after;
        String type = c != null && c.text ? TYPES.get(2) : TYPES.get(c != null && c.temporary ? 0 : 1);
        List<Question.Field> fields = new ArrayList<>(List.of(new Question.Field("Name", c == null ? "" : c.name, false),
                new Question.Field(c != null && c.locked ? LOCKED : "Password", "", true),
                new Question.Field("Topic", c == null ? "" : c.topic, false), Question.Field.tall("Description", c == null ? "" : c.description)));
        List<String> meaning = new ArrayList<>(List.of("name", "password", "topic", "description"));
        if (lasting) {
            fields.add(Question.Field.choice(TYPE, type, TYPES).on("Standard"));
            meaning.add("type");
        }
        if (all) {
            fields.add(Question.Field.choice("Sort This Channel After", before, List.copyOf(places.keySet())).on("Standard"));
            meaning.add("after");
            fields.add(Question.Field.check("Default Channel", c != null && c.main).on("Standard"));
            meaning.add("main");
        }
        fields.add(new Question.Field(MOST, c == null || c.limit == 0 ? "" : String.valueOf(c.limit), false).on("Advanced"));
        meaning.add("limit");
        fields.add(Question.Field.check("Moderated", c != null && c.moderated).on("Permissions"));
        meaning.add("moderated");
        for (int i = 0; ranks && i < RANKS.length; i++) {
            fields.add(new Question.Field(NEEDED + RANKED[i], c == null ? "0" : String.valueOf(c.ranks.get(i)), false).on("Permissions"));
            meaning.add(RANKS[i]);
        }
        String title = c != null ? "Edit Channel: " + c.title() : parent == 0 ? "Create Channel" : "Create Sub-Channel";
        ask(title, c == null ? "Create" : "Save", fields, a -> {
            Map<String, String> given = new HashMap<>();
            for (int i = 0; i < meaning.size(); i++) {
                given.put(meaning.get(i), a.get(i));
            }
            List<Object> m = new ArrayList<>(List.of("t", "channel", "parent", parent));
            given.forEach((what, value) -> {
                switch (what) {
                    case "password" -> { }
                    case "type" -> m.addAll(List.of("text", value.equals(TYPES.get(2)), "temporary", value.equals(TYPES.get(0))));
                    case "after" -> {
                        if (!value.equals(before)) {
                            m.addAll(List.of("after", places.getOrDefault(value, 0)));
                        }
                    }
                    case "main" -> {
                        if (!value.isEmpty()) {
                            m.addAll(List.of("main", true));
                        }
                    }
                    case "moderated" -> m.addAll(List.of("moderated", !value.isEmpty()));
                    case "name", "topic", "description" -> m.addAll(List.of(what, value));
                    default -> m.addAll(List.of(what, value.strip().matches("\\d{1,4}") ? Integer.parseInt(value.strip()) : 0));
                }
            });
            if (c != null) {
                m.addAll(List.of("channel", c.id));
            }
            String password = given.get("password");
            if (!password.isEmpty() && !password.equals("-")) { // the server never sees it
                String salt = ChannelKey.salt();
                key(password, salt, k -> {
                    keys.put(salt, k);
                    m.addAll(List.of("password", k.word(), "salt", salt));
                    tell(m.toArray());
                });
                return;
            }
            if (!password.isEmpty()) {
                m.addAll(List.of("password", ""));
            }
            tell(m.toArray());
        });
    }

    private List<Item> myMenu(State s) {
        List<Item> all = new ArrayList<>(List.of(check("Mute Microphone", muted(), () -> mute(!muted())), check("Mute Speakers", deaf, () -> deafen(!deaf)), Item.LINE,
                item("Change Nickname", () -> ask("Your name on this server", "Change", List.of(new Question.Field("Nickname", s.me().name, false)), a -> {
                    login = new Remote.Login(login.address(), a.get(0), login.password(), "", login.teamSpeak());
                    tell("t", "name", "name", a.get(0));
                })),
                item(away == null ? "Set Away" : "Set Online", () -> {
                    if (away != null) {
                        away = null;
                        status();
                    } else {
                        ask("Set away\nThe others see it at your name.", "Set Away", List.of(new Question.Field("Message (may stay empty)", "", false)), a -> {
                            away = a.get(0);
                            status();
                        });
                    }
                }),
                item("Change Description", () -> about(s.me())),
                sub("Avatar", avatarMenu(s)),
                item("Use Privilege Key", () -> ask("Use Privilege Key", "Use", List.of(new Question.Field("Enter Privilege Key:", "", false)), a -> tell("t", "key", "key", a.get(0))))));
        Space here = channel(s, s.me().channel);
        if (here != null && here.moderated && !here.talks && !s.may("voice.talkpower", here) && !s.me().talk) {
            boolean asks = s.me().asks;
            all.add(0, item(asks ? "Cancel Talk Power Request" : "Request Talk Power", () -> tell("t", "ask", "on", !asks)));
        }
        all.add(Item.LINE);
        all.addAll(more(s.me()));
        all.add(item("Client Connection Info", () -> info(s.me())));
        groups(s, s.me(), all);
        if (s.may("member.confirm") && !s.me().teamSpeak.isEmpty() && !s.me().confirmed) {
            all.add(item("Confirm Own TeamSpeak Identity", () -> tell("t", "confirm", "who", s.you, "on", true)));
        }
        return all;
    }

    private List<Item> avatarMenu(State s) {
        List<Item> all = new ArrayList<>(List.of(item("Set Avatar", () -> world.choose(true, files -> setAvatar(files.get(0))))));
        world.avatar().ifPresent(file -> all.add(item("Use the One from TeamSpeak", () -> setAvatar(file))));
        if (!s.me().avatar.isEmpty()) {
            all.add(item("Delete Avatar", () -> tell("t", "avatarDelete", "who", s.you)));
        }
        return all;
    }

    private void about(Guest g) {
        ask("The description of " + g.name, "Save", List.of(new Question.Field("Description", g.about, false)), a -> tell("t", "about", "who", g.id, "text", a.get(0)));
    }

    /** All channels as a menu, those below others in menus of their own. */
    private List<Item> channelsMenu(State s, int parent, Consumer<Space> action) {
        List<Item> all = new ArrayList<>();
        for (Space c : s.channels) {
            if (c.parent == parent) {
                all.add(item(c.title(), () -> action.accept(c)));
                List<Item> below = channelsMenu(s, c.id, action);
                if (!below.isEmpty()) {
                    all.add(sub("Below " + c.title(), below));
                }
            }
        }
        return all;
    }

    private void groups(State s, Guest g, List<Item> into) {
        if (s.may("group.edit") || s.may("group.give")) {
            into.add(item("Permissions", () -> ranks(g.member)));
        }
        List<Item> list = s.groups.stream().filter(Group::give).map(x -> {
            boolean has = g.groups.contains(x.id);
            return check(x.name, has, () -> tell("t", "group", "who", g.id, "group", x.id, "on", !has));
        }).toList();
        if (!list.isEmpty()) {
            into.add(sub("Set Server Group", list));
        }
        Space c = channel(s, g.channel);
        if (c != null && !c.gives.isEmpty() && (g.room == 0 || c.gives.contains(g.room))) {
            List<Item> rooms = new ArrayList<>(List.of(check("None", g.room == 0, () -> tell("t", "channelGroup", "who", g.id, "channel", c.id, "group", 0))));
            s.groups.stream().filter(x -> c.gives.contains(x.id)).forEach(x -> rooms.add(check(x.name, g.room == x.id, () -> tell("t", "channelGroup", "who", g.id, "channel", c.id, "group", x.id))));
            into.add(sub("Set Channel Group", rooms));
        }
    }

    private List<Item> personMenu(State s, Guest g) {
        List<Item> all = new ArrayList<>();
        all.add(item("Open Text Chat", () -> page.openChat(g.chat(), Icon.SILENT, g.name, true)));
        all.add(item("Poke Client", () -> ask("Poke " + g.name, "Poke", List.of(new Question.Field("Message (may stay empty)", "", false)),
                a -> tell("t", "poke", "who", g.id, "text", a.get(0)))));
        all.add(item("Client Connection Info", () -> info(g)));
        all.addAll(more(g));
        if (largestFile() > 0) {
            all.add(item("Send File", () -> world.choose(false, files -> {
                page.openChat(g.chat(), Icon.SILENT, g.name, true);
                send(g.chat(), files);
            })));
        }
        all.add(Item.LINE);
        List<Item> steps = new ArrayList<>();
        for (int p : new int[] {25, 50, 75, 100, 125, 150, 200}) {
            steps.add(check(p + " %", Math.round(volumes.getOrDefault(g.member, 1.0) * 100) == p, () -> {
                volumes.put(g.member, p / 100.0);
                Voice v = voice;
                if (v != null) {
                    v.volume(g.id, loudness(g));
                }
                draw();
            }));
        }
        all.add(sub("Change Volume", steps));
        boolean silent = quiet.contains(g.member);
        all.add(check("Mute Client", silent, () -> {
            if (!quiet.remove(g.member)) {
                quiet.add(g.member);
            }
            Voice v = voice;
            if (v != null) {
                v.volume(g.id, loudness(g));
            }
            draw();
        }));
        boolean blocked = blocks(g);
        all.add(check("Block Client", blocked, () -> {
            world.block(g.member, !blocked);
            Lines l = lines();
            if (l != null) {
                l.check();
            }
            if (blocked && blocks(g)) {
                bad("\"" + g.name + "\" is blocked in your TeamSpeak contacts. Change it there.");
            } else if (!blocked) {
                page.event(Tone.NORMAL, "You do not hear \"" + g.name + "\" any more, and do not see what they write. They are not told.");
            }
            Voice v = voice;
            if (v != null) {
                v.volume(g.id, loudness(g));
            }
            draw();
        }));
        if (s.may("member.report")) {
            all.add(item("Make a Complaint", () -> ask("Report " + g.name + "\nThis goes to those who look after this server. " + g.name + " is not told.", "Report",
                    List.of(new Question.Field("What happened?", "", false)), a -> tell("t", "report", "who", g.id, "text", a.get(0)))));
        }
        all.add(Item.LINE);
        Space in = channel(s, g.channel);
        boolean mine = in != null && in.yours;
        if (g.channel != s.me().channel && in != null) {
            all.add(item("Join Channel of Client", () -> enter(in.id)));
        }
        if (s.may("member.move", in)) {
            if (g.channel != s.me().channel) {
                all.add(item("Move Client to own Channel", () -> tell("t", "move", "who", g.id, "channel", s.me().channel)));
            }
            all.add(sub("Move Client to Channel", channelsMenu(s, 0, c -> tell("t", "move", "who", g.id, "channel", c.id))));
        }
        if (s.may("member.kick.channel", in)) {
            all.add(item("Kick Client from Channel", () -> ask("Kick " + g.name + " from the channel?", "Kick",
                    List.of(new Question.Field("Reason (may stay empty)", "", false)), a -> tell("t", "channelKick", "who", g.id, "reason", a.get(0)))));
        }
        if (s.may("member.kick.server")) {
            all.add(item("Kick Client from Server", () -> ask("Kick " + g.name + "?", "Kick", List.of(new Question.Field("Reason (may stay empty)", "", false)),
                    a -> tell("t", "kick", "who", g.id, "reason", a.get(0)))));
        }
        if (s.may("member.ban")) {
            all.add(sub("Ban Client", List.of(ban(g, "For an hour", 60), ban(g, "For a day", 1440), ban(g, "For ever", 0))));
        }
        if (s.may("member.warn")) {
            all.add(item("Warn Client", () -> ask("Warn " + g.name + "\nIt is kept in the log.", "Warn", List.of(new Question.Field("Reason", "", false)),
                    a -> tell("t", "warn", "who", g.id, "text", a.get(0)))));
        }
        all.add(Item.LINE);
        if (s.may("member.describe")) {
            all.add(item("Change Description", () -> about(g)));
        }
        if (s.may("member.avatar") && !g.avatar.isEmpty()) {
            all.add(item("Delete Avatar", () -> tell("t", "avatarDelete", "who", g.id)));
        }
        if (s.may("voice.talkpower", in) && in != null && in.moderated) {
            all.add(item(g.talk ? "Revoke Talk Power" : "Grant Talk Power", () -> tell("t", "talk", "who", g.id, "on", !g.talk)));
        }
        if (mine || in != null && !in.main && s.may("channel.edit", in)) {
            all.add(item("Make Channel Owner", () -> ask("Give the channel \"" + in.title() + "\" to " + g.name + "?", "Give", List.of(),
                    a -> tell("t", "channelOwner", "channel", in.id, "who", g.id))));
        }
        all.add(Item.LINE);
        groups(s, g, all);
        all.add(Item.LINE);
        if (s.may("member.confirm") && !g.teamSpeak.isEmpty()) {
            all.add(g.confirmed ? item("Identity Is Not Confirmed", () -> tell("t", "confirm", "who", g.id, "on", false))
                    : item("Confirm TeamSpeak Identity", () -> confirm(g)));
            all.add(item("Release TeamSpeak Identity", () -> ask("Release the TeamSpeak identity\nIt can then be used by whoever says next that it is theirs. "
                    + "This helps if the wrong person took it.", "Release", List.of(), a -> tell("t", "release", "who", g.id))));
        }
        return all;
    }

    private Item ban(Guest g, String text, int minutes) {
        return item(text, () -> ask("Ban " + g.name + " " + text.toLowerCase(Locale.ROOT) + "?", "Ban",
                List.of(new Question.Field("Reason (may stay empty)", "", false)), a -> tell("t", "ban", "who", g.id, "minutes", minutes, "reason", a.get(0))));
    }

    /** TeamSpeak's servers check identities, so a client that answers there with this identity is the right one. */
    private void confirm(Guest g) {
        page.event(Tone.NORMAL, "Asking \"" + g.name + "\" through TeamSpeak...");
        world.confirm(g.teamSpeak, g.member, yes -> {
            if (yes) {
                tell("t", "confirm", "who", g.id, "on", true);
                page.event(Tone.GOOD, "The TeamSpeak identity of \"" + g.name + "\" is confirmed.");
            } else {
                bad("Nobody with this identity answered. You both have to be on the same TeamSpeak server for this.");
            }
        });
    }

    private List<Item> serverMenu(State s) {
        List<Item> all = new ArrayList<>(List.of(check("Mute Microphone", muted(), () -> mute(!muted())), check("Mute Speakers", deaf, () -> deafen(!deaf)), Item.LINE));
        if (s.may("chat.server")) {
            all.add(item("Message to Everybody", () -> ask("Message to everybody\nEverybody on the server can read this.", "Send", List.of(new Question.Field("Message", "", false)),
                    a -> write(SERVER, a.get(0)))));
        }
        if (s.may("chat.offline")) {
            all.add(item("Offline Message", () -> ask("Offline message\nThey get it when they come the next time. Nobody else can read it, not even the server.", "Send",
                    List.of(new Question.Field("Nickname", "", false), Question.Field.tall("Message", "")), a -> {
                        if (!a.get(0).isBlank() && !a.get(1).isBlank()) {
                            waiting.put(nextUpload, new Waiting(new Letter(a.get(1).strip(), null), null, null));
                            tell("t", "find", "name", a.get(0).strip(), "number", nextUpload++);
                        }
                    })));
        }
        all.add(Item.LINE);
        if (creates(s, null)) {
            all.add(item("Create Channel", () -> edit(null, 0)));
        }
        if (s.may("channel.create.permanent")) {
            all.add(item("Create Spacer", () -> spacer(s, s.channels.stream().filter(c -> c.parent == 0).reduce((x, y) -> y).map(Space::id).orElse(0))));
        }
        all.add(Item.LINE);
        if (s.may("server.slots") && !s.may("server.edit")) {
            all.add(item("Change Slots", () -> ask("Slots\nHow many people can be here at the same time.", "Save", List.of(new Question.Field("Slots (0: no limit)", String.valueOf(s.slots), false)),
                    a -> slots(s, a.get(0)))));
        }
        if (s.may("server.edit")) {
            all.add(item("Edit Virtual Server", () -> editServer(s)));
            List<Item> banner = new ArrayList<>(List.of(item("Set Banner", () -> world.choose(true, files -> setPicture(files.get(0), Upload.BANNER, WIDE, HIGH)))));
            if (!s.banner.isEmpty()) {
                banner.add(item("Link", () -> ask("Link of the banner\nA click on it opens this address.", "Save", List.of(new Question.Field("Address (may stay empty)", s.bannerLink, false)),
                        a -> tell("t", "banner", "link", a.get(0)))));
                banner.add(item("Delete Banner", () -> tell("t", "banner", "delete", true)));
            }
            all.add(sub("Banner", banner));
        }
        if (s.may("server.tunnel")) {
            String link = "shadow://" + s.tunnel;
            all.add(s.tunnel.isEmpty() ? item("Start Tunnel", () -> ask("Start a tunnel?\nPeople can then connect from anywhere with a link, without an open port at your router. The link stays the same until you make a new one.\n\n"
                            + (s.password ? "They need the password of the server too." : "This server has no password: everybody who gets the link can enter."), "Start", List.of(), a -> tell("t", "tunnel", "on", true)))
                    : sub("Tunnel", List.of(item("Copy Link", () -> {
                        world.copy(link);
                        page.event(Tone.GOOD, "Copied: " + link);
                    }), item("New Link", () -> ask("Make a new link?\nThe old one stops working, and everybody who came through the tunnel is disconnected.", "New Link", List.of(), a -> tell("t", "tunnel", "on", true, "new", true))),
                    item("Stop Tunnel", () -> ask("Stop the tunnel?\nEverybody who came through it is disconnected.", "Stop", List.of(), a -> tell("t", "tunnel", "on", false))))));
        }
        if (s.may("group.edit") || s.may("group.give")) {
            all.add(item("Groups and Permissions", () -> ranks("")));
        }
        if (s.may("member.ban") && !s.bans.isEmpty()) {
            all.add(sub("Lift a Ban", s.bans.stream().map(b -> item(b.name + (b.reason.isEmpty() ? "" : " (" + b.reason + ")"),
                    () -> tell("t", "unban", "member", b.member))).toList()));
        }
        all.add(Item.LINE);
        all.add(item("Disconnect", this::leave));
        all.add(item("Disconnect and Close", this::close));
        return all;
    }

    private void slots(State s, String text) {
        if (text.strip().matches("\\d{1,5}") && Integer.parseInt(text.strip()) != s.slots) {
            tell("t", "slots", "slots", Integer.parseInt(text.strip()));
        }
    }

    private void editServer(State s) {
        List<Question.Field> fields = new ArrayList<>(List.of(new Question.Field("Name", s.name, false), new Question.Field("Welcome message (empty: as before)", "", false),
                new Question.Field(s.password ? "New password (empty: as before, - for none)" : "Password (empty: none)", "", true),
                Question.Field.check("Voices with Opus: better sound, 64 instead of 200 kbit/s for each", s.opus)));
        if (s.may("server.slots")) {
            fields.add(new Question.Field("Slots (0: no limit)", String.valueOf(s.slots), false));
        }
        ask("Edit the server", "Save", fields, a -> {
            List<Object> m = new ArrayList<>(List.of("t", "server", "name", a.get(0), "codec", a.get(3).isEmpty() ? "adpcm" : "opus"));
            if (!a.get(1).isEmpty()) {
                m.addAll(List.of("welcome", a.get(1)));
            }
            if (!a.get(2).isEmpty()) {
                m.addAll(List.of("password", a.get(2).equals("-") ? "" : a.get(2)));
            }
            tell(m.toArray());
            if (a.size() > 4) {
                slots(s, a.get(4));
            }
        });
    }

    // ---- the window about one person

    private void info(Guest g) {
        if (closeInfo != null) {
            closeInfo.run();
        }
        infoOf = g.id;
        InfoView[] mine = new InfoView[1];
        closeInfo = world.window("Client Connection Info: " + g.name, 500, 520, () -> {
            mine[0] = new InfoView(g.name, blocks(g) || avatars.get(g.avatar) == null ? null : new javax.swing.ImageIcon(avatars.get(g.avatar).toString()).getImage());
            info = mine[0];
            return mine[0];
        }, () -> {
            if (info == mine[0]) {
                info = null;
            }
        });
        tell("t", "info", "who", g.id);
    }

    private void info(Map<String, Object> m) {
        State s = state;
        Guest g = s == null ? null : s.people.get(Json.number(m, "id"));
        if (g == null || g.id != infoOf) {
            return;
        }
        long ping = Json.big(m, "ping");
        Map<String, String> all = ordered("Client", Json.text(m, "client") + (Json.text(m, "platform").isEmpty() ? "" : " on " + Json.text(m, "platform")),
                "Server groups", String.join(", ", s.groups.stream().filter(x -> g.groups.contains(x.id)).map(Group::name).toList()),
                "Address", Json.text(m, "address"), "Ping", ping < 0 ? "" : ping + " ms", "Sound", Json.yes(m, "udp") ? "UDP" : "Over the connection",
                "Connected for", InfoView.time(Json.big(m, "online")), "Idle for", InfoView.time(Json.big(m, "idle")),
                "First visit", TIME.format(Instant.ofEpochMilli(Json.big(m, "first"))), "Visits", Json.big(m, "visits"), "Time here in all", InfoView.time(Json.big(m, "allOnline")),
                "Time spoken", InfoView.time(Json.big(m, "voice")), "Messages", Json.big(m, "messages"),
                "TeamSpeak identity", g.teamSpeak.isEmpty() ? "" : g.teamSpeak + (g.confirmed ? " (confirmed)" : " (not confirmed)"),
                "Shadow identity", g.member);
        InfoView v = info;
        if (v != null) {
            java.awt.EventQueue.invokeLater(() -> v.show(all));
        }
        world.after(1, () -> {
            if (info != null && infoOf == g.id && state != null) {
                tell("t", "info", "who", g.id);
            }
        });
    }

    /** What the window for groups does, for the tests. */
    RanksView.Desk desk() {
        return desk;
    }

    /** The window for groups and permissions. @param member whom it shows first, or empty */
    private void ranks(String member) {
        State s = state;
        if (s == null) {
            return;
        }
        if (closeRanks != null) {
            closeRanks.run();
        }
        RanksView[] mine = new RanksView[1];
        desk = new RanksView.Desk() {
            @Override
            public void tell(Object... pairs) {
                world.run(() -> Room.this.tell(pairs));
            }

            @Override
            public void ask(String text, String yes, Runnable then) {
                world.run(() -> Room.this.ask(text, yes, List.of(), a -> then.run()));
            }

            @Override
            public Path picture(String who) {
                State now = Room.this.state;
                return now == null ? null : now.people.values().stream().filter(g -> g.member.equals(who) && !g.avatar.isEmpty() && !blocks(g)).map(g -> avatars.get(g.avatar))
                        .filter(java.util.Objects::nonNull).findFirst().orElse(null);
            }

            @Override
            public Path icon(int group) {
                State now = Room.this.state;
                return now == null ? null : now.groups.stream().filter(g -> g.id == group).map(g -> avatars.get(g.icon)).filter(java.util.Objects::nonNull).findFirst().orElse(null);
            }

            @Override
            public void chooseIcon(int group) {
                world.run(() -> world.choose(true, files -> setPicture(files.get(0), Upload.ICON + group, 32, 32)));
            }
        };
        closeRanks = world.window("Groups and permissions: " + s.name, 940, 690, () -> {
            mine[0] = new RanksView(desk, s, member);
            ranks = mine[0];
            return mine[0];
        }, () -> {
            if (ranks == mine[0]) {
                ranks = null;
            }
        });
    }
}
