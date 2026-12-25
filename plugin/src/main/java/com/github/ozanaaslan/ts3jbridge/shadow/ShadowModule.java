package com.github.ozanaaslan.ts3jbridge.shadow;

import com.github.ozanaaslan.ts3jbridge.api.audio.AudioClip;
import com.github.ozanaaslan.ts3jbridge.api.audio.Sound;
import com.github.ozanaaslan.ts3jbridge.api.client.Client;
import com.github.ozanaaslan.ts3jbridge.api.client.Contacts;
import com.github.ozanaaslan.ts3jbridge.api.client.Server;
import com.github.ozanaaslan.ts3jbridge.api.event.Subscription;
import com.github.ozanaaslan.ts3jbridge.api.event.sdk.TextMessageEvent;
import com.github.ozanaaslan.ts3jbridge.api.module.Module;
import com.github.ozanaaslan.ts3jbridge.api.module.ModuleInfo;
import com.github.ozanaaslan.ts3jbridge.api.settings.Setting;
import com.github.ozanaaslan.ts3jbridge.api.ui.ConnectRequest;
import com.github.ozanaaslan.ts3jbridge.api.ui.Panel;
import com.github.ozanaaslan.ts3jbridge.api.ui.ServerPage;
import com.github.ozanaaslan.ts3jbridge.direct.DirectModule;
import com.github.ozanaaslan.ts3jbridge.direct.Line;
import com.github.ozanaaslan.ts3jbridge.direct.Person;
import com.github.ozanaaslan.ts3jbridge.files.FilesModule;
import java.awt.EventQueue;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;
import javax.swing.JFileChooser;
import javax.swing.filechooser.FileNameExtensionFilter;

/** Private calls beside the server over direct connections, and servers of its own with shadow://address. */
public final class ShadowModule extends Module {

    private static final String KIND = "shadow";

    private DirectModule direct;
    private Calls calls;
    private Setting<Boolean> teamSpeakDevices;
    private Setting<Boolean> ring;
    private Setting<String> pack;
    private Setting<Integer> needed;
    private Setting<Integer> callMe;
    private Setting<Integer> soundboard;
    private Sounds sounds;
    private Setting<Boolean> showPictures;
    private Path pictures;
    private final Set<String> blocked = ConcurrentHashMap.newKeySet();
    private final List<Room> rooms = new java.util.concurrent.CopyOnWriteArrayList<>(); // a tab each; changed on the Swing thread
    private volatile Room speaker; // the one with the microphone, as in TeamSpeak; null for none
    private final Map<String, Consumer<Boolean>> asked = new ConcurrentHashMap<>(); // questions through TeamSpeak
    private volatile String member = "";
    private final Set<String> talking = new HashSet<>(); // what needs TeamSpeak's microphone muted; these three with the lock
    private final Set<Long> seen = new HashSet<>();      // servers since then
    private final Set<Long> muted = new HashSet<>();     // muted by this module
    private volatile boolean alsoHeard;
    private volatile Server talkServer; // where the person was found, for the devices and the ringing

    // Swing thread
    private ServerPage tab;
    private CallView content;
    private Subscription looking;
    private Panel question;
    private Calls.State shown = Calls.State.NONE;
    private boolean shownMuted;
    private volatile boolean deaf;
    private int turn;
    private Subscription ringing;
    private Sound tone;

    @Override
    public void onEnable() {
        direct = context().modules().instance("direct", DirectModule.class).orElseThrow();
        teamSpeakDevices = settings().check("devices", "Use the microphone and speakers chosen in TeamSpeak", true)
                .help("Otherwise the usual ones of the system. Counts from the next call.");
        ring = settings().check("ring", "Play a sound when somebody calls", true);
        pack = settings().choice("sounds", "Sounds of TeamSpeak to use", "default", "default", "default_male", Sounds.OFF);
        showPictures = settings().check("pictures", "Show pictures in the chat of servers", true);
        blocked.addAll(store().get("blocked", List.<String>of()));
        pictures = dataFolder().resolve("pictures");
        try {
            Files.createDirectories(pictures);
            try (DirectoryStream<Path> old = Files.newDirectoryStream(pictures)) {
                for (Path p : old) {
                    Files.deleteIfExists(p);
                }
            }
        } catch (IOException e) {
            logger().warn("The pictures of last time are still there: {}", e.toString());
        }
        needed = settings().number("needed", "Loudness from which you are heard on a server, 0 for always", 12, 0, 200);
        needed.onChange(v -> EventQueue.invokeLater(() -> {
            rooms.forEach(r -> r.needed(v / 1000.0));
        }));
        sounds = new Sounds(Path.of(teamSpeak().sdk().getResourcesPath(), "sound"), pack::get);
        ui().onConnect("shadow", r -> EventQueue.invokeLater(() -> connect(r)));
        soundboard = settings().number("soundboard", "Volume of the sounds that people play from the server (%), 0 for none", 50, 0, 100);
        callMe = settings().number("callme", "How many minutes a request with shadow://callme can be accepted", 10, 1, 1440);
        events().subscribe(TextMessageEvent.class, e -> wish(e.fromUniqueIdentifier(), e.message(), System.currentTimeMillis()));
        events().subscribe(ShadowEvent.Message.class, e -> wish(e.person(), e.text(), System.currentTimeMillis()));
        events().subscribe(ShadowEvent.Log.class, e -> e.posts().forEach(p -> wish(p.person(), p.text(), Math.min(p.time(), System.currentTimeMillis()))));
        ui().onLink("shadow", l -> follow(l.address(), l.uniqueId(), false));
        timers().every(0.1, () -> EventQueue.invokeLater(() -> {
            rooms.forEach(Room::look);
        }));
        timers().every(1, () -> {
            synchronized (talking) {
                if (talking.stream().anyMatch(t -> t.startsWith("server"))) {
                    silenceTeamSpeak();
                }
            }
        });
        calls = new Calls(new TeamSpeakWorld(), logger(), v -> EventQueue.invokeLater(() -> show(v)));
        peers().onMessage(this::received);
        hooks().clientMenu("Shadow call", this::choose);
        hooks().hotkey("mute", "Shadow: mute or unmute", () -> EventQueue.invokeLater(() -> {
            Room room = speaker != null ? speaker : inFront();
            if (shown == Calls.State.TALKING || room == null) {
                calls.mute(!calls.view().muted());
            } else {
                room.mute(!room.muted());
            }
        }));
        hooks().hotkey("end", "Shadow: hang up", () -> calls.end());
    }

    @Override
    public void onDisable() {
        if (calls != null) {
            calls.close();
        }
        try {
            EventQueue.invokeAndWait(() -> {
                List.copyOf(rooms).forEach(Room::close);
            });
        } catch (InterruptedException | java.lang.reflect.InvocationTargetException e) {
            logger().debug("The server was not left in time: {}", e.toString());
        }
    }

    private static final java.util.regex.Pattern CALL_ME = java.util.regex.Pattern.compile("(?i)shadow://callme(?![\\w.-])");
    private final Map<String, Long> wishes = new java.util.concurrent.ConcurrentHashMap<>(); // when somebody last asked to be called

    private void wish(ShadowSession.Person from, String text, long when) {
        if (from.confirmed()) {
            wish(from.teamSpeak(), text, when);
        }
    }

    private void wish(String from, String text, long when) {
        if (from != null && !from.isEmpty() && text != null && CALL_ME.matcher(text).find()) {
            wishes.values().removeIf(t -> System.currentTimeMillis() - t > callFor());
            wishes.merge(from, when, Math::max);
        }
    }

    /** How long a request with {@code shadow://callme} can be accepted, in milliseconds. */
    public long callFor() {
        return callMe.get() * 60_000L;
    }

    private void received(Client from, String text) {
        String[] p = text.split("\\|", 4);
        if (p.length == 3 && p[0].equals("who")) { // "are you this member of a Shadow server?"
            if (!member.isEmpty() && p[2].equals(member) && p[1].matches("[a-f0-9]{16}")) {
                peers().sendTo(from, "me|" + p[1] + "|yes");
            }
        } else if (p.length == 3 && p[0].equals("me")) {
            Consumer<Boolean> waiting = asked.remove(p[1] + from.uniqueId());
            if (waiting != null) {
                waiting.accept(true);
            }
        } else {
            calls.received(DirectModule.person(from), text);
        }
    }

    /** For other modules: the servers and calls the user is in, none if there is no connection. First the server with the microphone, last a call. */
    public List<ShadowSession> sessions() {
        List<ShadowSession> all = new ArrayList<>();
        Room first = speaker;
        rooms.stream().filter(Room::isConnected).sorted(java.util.Comparator.comparing(r -> r != first)).forEach(all::add);
        if (call.isConnected()) {
            all.add(call);
        }
        return all;
    }

    private final CallSession call = new CallSession();
    private final List<java.util.function.Function<ShadowSession.Person, List<ServerPage.Item>>> callMenus = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final Map<String, Path> callSigns = new ConcurrentHashMap<>(); // by person and what it says
    private volatile String callUid = ""; // of the user; still known when the server is gone
    private volatile String callName = "";

    /** A call between two people, as other modules see it. */
    private final class CallSession implements ShadowSession {
        @Override
        public boolean isServer() {
            return false;
        }

        @Override
        public String name() {
            Calls.View v = calls.view();
            return v.who() == null ? "" : CallView.name(v.who().name());
        }

        @Override
        public boolean isConnected() {
            return calls != null && calls.view().state() == Calls.State.TALKING;
        }

        @Override
        public Optional<Person> self() {
            Calls.View v = calls.view();
            return Optional.ofNullable(!isConnected() ? null : new Person(Ties.id(callUid), "", callName, 0, v.muted(), deaf, false, false, callUid, true));
        }

        @Override
        public List<Person> people() {
            Calls.View v = calls.view();
            List<Person> all = new ArrayList<>();
            self().ifPresent(all::add);
            if (isConnected()) {
                v.others().forEach(o -> all.add(other(o)));
            }
            return all;
        }

        private Person other(Calls.Other o) {
            Voice v = calls.view().voice();
            return new Person(Ties.id(o.who().clientUid()), "", CallView.name(o.who().name()), 0, o.muted(), false, false, v != null && v.level(o.number()) > Voice.SPEAKS,
                    o.who().clientUid(), true);
        }

        @Override
        public List<Channel> channels() {
            return List.of();
        }

        @Override
        public void say(String text) {
            EventQueue.invokeLater(() -> write(text));
        }

        @Override
        public void sayTo(Person person, String text) {
            say(text);
        }

        @Override
        public void say(String chat, String text) {
            say(text);
        }

        @Override
        public long largestFile() {
            return 0; // files go directly there, see the module Send Files
        }

        @Override
        public CompletableFuture<Shared> share(String chat, Path file, DoubleConsumer progress) {
            return CompletableFuture.failedFuture(new IOException("There is no server for files."));
        }

        @Override
        public CompletableFuture<Path> fetch(Shared file, Path to, DoubleConsumer progress) {
            return CompletableFuture.failedFuture(new IOException("There is no server for files."));
        }

        @Override
        public String link(Shared file) {
            return "";
        }

        @Override
        public Optional<Path> avatar(Person person) {
            return Optional.empty();
        }

        @Override
        public String chatInFront() {
            return CHANNEL;
        }

        @Override
        public Subscription onChat(Consumer<String> handler) {
            return () -> { }; // there is only one
        }

        @Override
        public Subscription onWrite(BiPredicate<String, String> handler) {
            return () -> { };
        }

        @Override
        public Optional<Playing> speak(short[] sound, double others) {
            return Optional.ofNullable(isConnected() ? calls.view().voice() : null).map(v -> v.say(sound, others));
        }

        @Override
        public Optional<Playing> listen(short[] sound, double volume) {
            return Optional.ofNullable(isConnected() ? calls.view().voice() : null).map(v -> v.hear(sound, -1, volume));
        }

        @Override
        public ServerPage page() {
            return tab;
        }

        @Override
        public void poke(Person person, String text) { }

        /** Directly to the others, so it also works after the server is gone. */
        @Override
        public Optional<com.github.ozanaaslan.ts3jbridge.direct.Circle> circle(String kind) {
            return isConnected() ? calls.circle(kind) : Optional.empty();
        }

        @Override
        public int video() {
            return isConnected() ? Integer.MAX_VALUE : 0;
        }

        @Override
        public Subscription onMenu(java.util.function.Function<Person, List<ServerPage.Item>> entries) {
            callMenus.add(entries);
            return () -> callMenus.remove(entries);
        }

        @Override
        public void sign(int person, String key, java.awt.image.BufferedImage picture) {
            Path old = null;
            if (picture == null) {
                old = callSigns.remove(person + "|" + key);
            } else {
                Path file = pictures.resolve("sign-" + System.nanoTime() + ".png");
                try {
                    javax.imageio.ImageIO.write(picture, "png", file.toFile());
                    old = callSigns.put(person + "|" + key, file);
                } catch (IOException e) {
                    logger().debug("No sign: {}", e.toString());
                }
            }
            EventQueue.invokeLater(ShadowModule.this::again);
            if (old != null) {
                Path gone = old;
                timers().after(5, () -> { // may be drawn right now
                    try {
                        Files.deleteIfExists(gone);
                    } catch (IOException e) {
                        // the folder is emptied at the next start
                    }
                });
            }
        }

        @Override
        public void play(short[] sound) {
            Voice v = isConnected() ? calls.view().voice() : null;
            if (v != null && !deaf) {
                v.play(sound);
            }
        }

        /** The person as other modules see them; 0 is the user. */
        private Optional<Person> person(int number) {
            return number == 0 ? self() : calls.view().others().stream().filter(o -> o.number() == number).findFirst().map(this::other);
        }

        @Override
        public void join(Channel channel) { }
    }

    /** From the user to the other person of the call. Swing thread. */
    private void write(String text) {
        if (content != null && shown == Calls.State.TALKING) {
            String cut = text.strip();
            calls.say(cut);
            content.own(cut);
            call.self().ifPresent(p -> events().post(new ShadowEvent.Message(call, p, ShadowSession.CHANNEL, true, cut, null)));
            play("CHAT_SENT_MESSAGE_CLIENT");
        } else if (tab != null) {
            tab.event(ServerPage.Tone.BAD, "Nobody is connected, so this was not sent.");
        }
    }

    // ---- servers

    private Panel poked;

    private void connect(ConnectRequest r) {
        Address address;
        Identity identity;
        try {
            address = Address.of(r.address());
            identity = Identity.in(dataFolder().resolve("identity.key"));
        } catch (IllegalArgumentException | IOException e) {
            show(e.getMessage());
            return;
        }
        for (Room old : rooms) {
            if (old.address().equals(address) && old.isConnected()) { // the same person cannot be there twice
                old.page().show();
                return;
            }
        }
        for (Room old : List.copyOf(rooms)) {
            if (old.address().equals(address) || !r.newTab() && old.page().isInFront()) {
                old.close(); // as in TeamSpeak: in place of this one
            }
        }
        member = identity.member();
        Server here = teamSpeak().servers().current().filter(Server::isConnected).orElseGet(() -> teamSpeak().servers().connected().stream().findFirst().orElse(null));
        String name = r.nickname();
        if (here != null) {
            talkServer = here;
            store().set("teamSpeak", here.self().uniqueId());
            name = name.isEmpty() ? here.self().nickname() : name;
        }
        RoomWorld world = new RoomWorld();
        world.mine = new Room(world, identity, new Remote.Login(address, name, r.password(), r.privilegeKey(), store().get("teamSpeak", "")));
        rooms.add(world.mine);
        speak(world.mine);
    }

    /** The microphone is on one server at a time. */
    private void speak(Room to) {
        speaker = to;
        rooms.forEach(r -> r.idle(r != to));
        events().post(new ShadowEvent.Speaking(to));
    }

    private Room inFront() {
        return rooms.stream().filter(r -> r.page().isInFront()).findFirst().orElse(null);
    }

    private final class RoomWorld implements Room.World {
        private final String why = "server " + System.identityHashCode(this);
        private Room mine;

        @Override
        public void run(Runnable what) {
            EventQueue.invokeLater(() -> {
                try {
                    what.run();
                } catch (RuntimeException e) {
                    logger().error("Shadow", e);
                }
            });
        }

        @Override
        public void after(double seconds, Runnable what) {
            timers().after(seconds, () -> run(what));
        }

        @Override
        public ServerPage page(String title) {
            return ui().serverPage(title);
        }

        @Override
        public String known(Address address) {
            return store().get("server " + address, "");
        }

        @Override
        public void remember(Address address, String fingerprint) {
            store().set("server " + address, fingerprint);
        }

        @Override
        public void copy(String text) {
            EventQueue.invokeLater(() -> {
                try {
                    java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new java.awt.datatransfer.StringSelection(text), null);
                } catch (IllegalStateException e) {
                    logger().warn("Another program holds the clipboard"); // the link also stands in the chat
                }
            });
        }

        @Override
        public Voice voice(Voice.Way way) {
            return new Voice(way, needed.get() / 1000.0, new JavaDevices(() -> device(true), () -> device(false)), logger());
        }

        @Override
        public short[] sound(String event) {
            return sounds.get(event);
        }

        @Override
        public void teamSpeak(boolean mute) {
            if (mute) {
                muteTeamSpeak(why);
                mine.elsewhere(shown == Calls.State.TALKING);
            } else {
                restoreTeamSpeak(why);
            }
        }

        @Override
        public void ask(String text, String yes, List<Question.Field> fields, Consumer<List<String>> answer) {
            Panel[] mine = new Panel[1];
            Consumer<List<String>> once = a -> {
                Panel p = mine[0];
                mine[0] = null;
                if (p != null) {
                    p.remove();
                    if (a != null) {
                        answer.accept(a);
                    }
                }
            };
            int wide = fields.stream().anyMatch(Question.Field::tall) ? 540 : 430;
            boolean channel = fields.stream().anyMatch(f -> !f.tab().isEmpty());
            mine[0] = channel ? ui().window(text, ChannelWindow.WIDE, ChannelWindow.HIGH, () -> ChannelWindow.of(fields, once))
                    : text.equals("Use Privilege Key") ? ui().window(text, 320, 110, () -> ChannelWindow.line(fields.get(0).label(), once)) : ui().window("Shadow", wide, Question.height(text, fields, wide), () -> Question.of(wide, text, fields, yes, once));
            mine[0].onClosed(() -> once.accept(null));
            mine[0].show();
        }

        @Override
        public Runnable window(String title, int width, int height, java.util.function.Supplier<javax.swing.JComponent> made, Runnable closed) {
            Panel p = ui().window(title, width, height, made);
            p.onClosed(closed);
            p.show();
            return p::remove;
        }

        @Override
        public void confirm(String uid, String who, Consumer<Boolean> answer) {
            byte[] bytes = new byte[8];
            new SecureRandom().nextBytes(bytes);
            String number = HexFormat.of().formatHex(bytes);
            asked.put(number + uid, yes -> run(() -> answer.accept(yes)));
            for (Server s : ShadowModule.this.teamSpeak().servers().connected()) {
                s.clientByUid(uid).ifPresent(c -> peers().sendTo(c, "who|" + number + "|" + who));
            }
            after(6, () -> {
                if (asked.remove(number + uid) != null) {
                    answer.accept(false);
                }
            });
        }

        @Override
        public Path folder() {
            return pictures;
        }

        @Override
        public void background(Runnable what) {
            Thread.ofVirtual().name("shadow-files").start(what);
        }

        @Override
        public double soundboard() {
            return soundboard.get() / 100.0;
        }

        @Override
        public boolean showsPictures() {
            return showPictures.get();
        }

        @Override
        public boolean blocks(String member, String uid) {
            return blocked.contains(member) || !uid.isEmpty() && ShadowModule.this.teamSpeak().contacts().of(uid) == Contacts.Relation.BLOCKED;
        }

        @Override
        public void block(String member, boolean value) {
            if (value ? blocked.add(member) : blocked.remove(member)) {
                store().set("blocked", List.copyOf(blocked));
            }
        }

        @Override
        public void choose(boolean picture, Consumer<List<Path>> files) {
            JFileChooser chooser = new JFileChooser();
            chooser.setMultiSelectionEnabled(!picture);
            if (picture) {
                chooser.setFileFilter(new FileNameExtensionFilter("Pictures", "png", "jpg", "jpeg", "gif", "bmp"));
            }
            chooser.setApproveButtonText(picture ? "Use" : "Send");
            if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                files.accept(picture ? List.of(chooser.getSelectedFile().toPath()) : Arrays.stream(chooser.getSelectedFiles()).map(java.io.File::toPath).toList());
            }
        }

        @Override
        public Optional<Path> avatar() {
            for (Server s : ShadowModule.this.teamSpeak().servers().connected()) {
                try {
                    Path p = Path.of(ShadowModule.this.teamSpeak().sdk().getAvatar(s.id(), s.self().id()));
                    if (Files.isRegularFile(p)) {
                        return Optional.of(p);
                    }
                } catch (RuntimeException e) {
                    // none there
                }
            }
            return Optional.empty();
        }

        @Override
        public Optional<String> keep(Path file, String name) throws IOException {
            return context().modules().find("files").flatMap(ModuleInfo::instance).isPresent() ? Optional.of(Keeper.keep(ShadowModule.this, file, name)) : Optional.empty();
        }

        @Override
        public void post(ShadowEvent event) {
            events().post(event);
        }

        @Override
        public void follow(String link, String from) {
            ShadowModule.this.follow(link, from, false);
        }

        @Override
        public void poke(String text) {
            if (poked != null) {
                return; // one window is enough, the rest is in the chat
            }
            Runnable gone = () -> run(() -> {
                Panel p = poked;
                poked = null;
                if (p != null) {
                    p.remove();
                }
            });
            poked = ui().window("Poke", 400, Question.height(text, List.of(), 400) + 20, () -> Question.of(400, text, "", "", "OK", a -> gone.run()));
            poked.onClosed(gone);
            poked.show();
        }

        @Override
        public void closed(Room which) {
            rooms.remove(which);
            if (speaker == which) {
                speaker = null; // never by itself to another server: nobody there should hear what was not meant for them
            }
            events().post(new ShadowEvent.Closed(which));
        }

        @Override
        public void speak(Room to) {
            ShadowModule.this.speak(to);
        }
    }

    /** Apart, because the module Send Files may be missing. */
    private static final class Keeper {
        static String keep(ShadowModule m, Path file, String name) throws IOException {
            return m.context().modules().instance("files", FilesModule.class).orElseThrow().keep(file, name);
        }
    }

    // ---- the microphone in TeamSpeak

    private void muteTeamSpeak(String why) {
        synchronized (talking) {
            talking.add(why);
            silenceTeamSpeak();
        }
    }

    /** Every server once: what the user switches on again stays on. */
    private void silenceTeamSpeak() {
        boolean heard = false;
        for (Server s : teamSpeak().servers().connected()) {
            try {
                if (seen.add(s.id())) {
                    if (!s.self().isMicrophoneMuted()) {
                        muted.add(s.id());
                        s.setMicrophoneMuted(true).onError(e -> logger().warn("The microphone could not be muted in TeamSpeak: {}", e.getMessage()));
                    }
                } else {
                    heard |= !s.self().isMicrophoneMuted();
                }
            } catch (RuntimeException e) {
                logger().debug("Microphone of a server: {}", e.toString()); // it was closed this moment
            }
        }
        alsoHeard = heard;
    }

    /** As it was before, unless something else still needs it. */
    private void restoreTeamSpeak(String why) {
        synchronized (talking) {
            if (!talking.remove(why) || !talking.isEmpty()) {
                return;
            }
            for (long id : muted) {
                try {
                    Server s = teamSpeak().servers().get(id);
                    if (s.isConnected() && s.self().isMicrophoneMuted()) {
                        s.setMicrophoneMuted(false);
                    }
                } catch (RuntimeException e) {
                    logger().debug("Microphone of a server: {}", e.toString());
                }
            }
            muted.clear();
            seen.clear();
            alsoHeard = false;
        }
    }

    // ---- calling

    /**
     * Follows a link that begins with {@code shadow://}: to a server, or to a call with the person who wrote {@code shadow://callme}.
     *
     * @param from the TeamSpeak ID of the writer, or empty if it is not known
     * @param sure the user already knows that a call connects both computers directly
     */
    public void follow(String link, String from, boolean sure) {
        if (link.matches("(?i)shadow://callme([/?#].*)?")) {
            Client who = from.isEmpty() ? null : teamSpeak().servers().connected().stream().flatMap(s -> s.clientByUid(from).stream()).findFirst().orElse(null);
            if (from.isEmpty()) {
                answer("Who wrote this cannot be told for sure, so nobody is called. Find the person on a TeamSpeak server, right-click and choose Shadow call.");
            } else if (who == null) {
                answer("The person who wrote this is on none of your TeamSpeak servers now.");
            } else if (!who.isSelf() && System.currentTimeMillis() - wishes.getOrDefault(from, 0L) > callFor()) {
                answer("This request has expired. Whoever still wants a call can write shadow://callme again.");
            } else {
                choose(who, sure);
            }
            return;
        }
        Address address;
        try {
            address = Address.of(link);
        } catch (IllegalArgumentException e) {
            answer(e.getMessage());
            return;
        }
        java.util.regex.Matcher word = java.util.regex.Pattern.compile("[?&]password=([^&#]{1,300})").matcher(link);
        String password = "";
        try {
            password = word.find() ? java.net.URLDecoder.decode(word.group(1), java.nio.charset.StandardCharsets.UTF_8) : "";
        } catch (IllegalArgumentException e) {
            // the server will ask for it
        }
        ConnectRequest request = new ConnectRequest(address.toString(), "", password, "", true);
        EventQueue.invokeLater(() -> {
            connect(request);
        });
    }

    /** Where the user is looking: a server of ours or TeamSpeak's own tab. */
    private void answer(String text) {
        EventQueue.invokeLater(() -> {
            Room room = inFront();
            if (room != null) {
                room.bad(text);
            } else {
                show(text);
            }
        });
    }

    private void choose(Client to) {
        choose(to, false);
    }

    private void choose(Client to, boolean sure) {
        if (to.isSelf()) {
            answer("This would be a call with yourself. Others can call you, with this link or with a right click on your name.");
            return;
        }
        Calls.State now = calls.view().state();
        boolean more = now == Calls.State.TALKING;
        if (!more && now != Calls.State.NONE && now != Calls.State.ENDED) {
            answer("End the other call first.");
            return;
        }
        Person who = DirectModule.person(to);
        if (direct.blocks(who)) {
            answer("You have blocked this person.");
        } else if (sure || direct.trusts(who)) {
            calls.call(who);
        } else {
            String name = CallView.name(who.name());
            EventQueue.invokeLater(() -> ask((more ? "Add " + name + " to the call?" : "Call " + name + " privately?") + "\n\nThis connects your computers directly, so " + name
                    + " could see your IP address after accepting." + (more ? " The others in the call are asked too." : ""), "Cancel", "Always", "Call", answer -> {
                        if (answer.equals("Always")) {
                            direct.trust(who);
                        }
                        if (!answer.equals("Cancel")) {
                            calls.call(who);
                        }
                    }));
        }
    }

    // ---- the view, on the Swing thread

    /** What TeamSpeak would play, in a direct call. */
    private void play(String event) {
        short[] sound = deaf ? new short[0] : sounds.get(event);
        Server server = talkServer;
        if (sound.length == 0 || server == null) {
            return;
        }
        short[] both = new short[sound.length * 2];
        for (int i = 0; i < both.length; i++) {
            both[i] = sound[i / 2];
        }
        try {
            audio().play(server, new AudioClip(both));
        } catch (RuntimeException e) {
            logger().debug("No sound: {}", e.toString());
        }
    }

    private void show(Calls.View v) {
        boolean changed = v.state() != shown;
        if (changed && v.state() == Calls.State.TALKING) {
            shownMuted = v.muted();
            play("CONNECTION_CONNECTED");
        } else if (changed && shown == Calls.State.TALKING) {
            play("CONNECTION_DISCONNECTED");
            events().post(new ShadowEvent.Disconnected(call));
        } else if (v.state() == Calls.State.TALKING && v.muted() != shownMuted) {
            shownMuted = v.muted();
            play(shownMuted ? "SOUND_CAPTURE_MUTED" : "SOUND_CAPTURE_UNMUTED");
        }
        shown = v.state();
        if (changed) {
            turn++;
            if (question != null) {
                question.remove();
                question = null;
            }
            silence();
            rooms.forEach(r -> r.elsewhere(v.state() == Calls.State.TALKING));
        }
        switch (v.state()) {
            case NONE -> close();
            case RINGING -> {
                if (changed) {
                    String name = CallView.name(v.who().name());
                    int people = calls.size();
                    ask(name + (people > 1 ? " calls you into a private call with " + people + " people.\n\nThis connects your computers directly, so all of them could see your IP address. "
                            : " calls you privately.\n\nThis connects your computers directly, so " + name + " could see your IP address. ")
                            + "Your microphone in TeamSpeak is muted during the call.", "Decline", "", "Accept", answer -> {
                                if (answer.equals("Accept")) {
                                    calls.accept();
                                } else {
                                    calls.end();
                                }
                            });
                    if (ring.get()) {
                        ring(v.who());
                    }
                }
            }
            default -> {
                if (v.state() == Calls.State.ENDED && tab == null) {
                    if (changed && !v.text().isEmpty()) {
                        show(CallView.name(v.who().name()) + ": " + v.text());
                    }
                    return;
                }
                open(v);
                content.show(v);
                loudness(v.voice());
                if (changed && v.state() == Calls.State.TALKING) {
                    events().post(new ShadowEvent.Connected(call)); // now there is a page
                }
                if (v.state() == Calls.State.ENDED && changed) {
                    int mine = turn;
                    timers().after(6, () -> EventQueue.invokeLater(() -> {
                        if (turn == mine) {
                            close();
                        }
                    }));
                }
            }
        }
    }

    private void open(Calls.View v) {
        if (tab != null) {
            return;
        }
        deaf = false;
        tab = ui().serverPage("Shadow: " + CallView.name(v.who().name()));
        content = new CallView(tab, myName(v.who()), new CallView.Actions() {
            @Override
            public void mute(boolean value) {
                calls.mute(value);
            }

            @Override
            public void deafen(boolean value) {
                if (value) {
                    play("SOUND_PLAYBACK_MUTED");
                }
                deaf = value;
                play("SOUND_PLAYBACK_UNMUTED"); // is silent if deaf
                loudness(calls.view().voice());
                EventQueue.invokeLater(() -> again());
            }

            @Override
            public void volume(int number, double value) {
                Voice v = calls.view().voice();
                if (v != null) {
                    v.volume(number, value);
                }
                EventQueue.invokeLater(() -> again());
            }

            @Override
            public void say(String text) {
                EventQueue.invokeLater(() -> write(text));
            }

            @Override
            public void end() {
                calls.end();
            }

            @Override
            public List<ServerPage.Item> more(int number) {
                return call.person(number).map(p -> callMenus.stream().flatMap(f -> f.apply(p).stream()).toList()).orElse(List.of());
            }

            @Override
            public List<Path> signs(int number) {
                if (callSigns.isEmpty()) {
                    return List.of();
                }
                String of = call.person(number).map(p -> p.id() + "|").orElse("?");
                return callSigns.entrySet().stream().filter(e -> e.getKey().startsWith(of)).map(Map.Entry::getValue).toList();
            }
        });
        tab.onLink(link -> {
            if (link.regionMatches(true, 0, "shadow://", 0, 9)) {
                follow(link, "", false);
                return true;
            }
            return false;
        });
        tab.show();
        looking = timers().every(0.1, () -> EventQueue.invokeLater(() -> {
            if (content != null) {
                content.look(alsoHeard);
            }
        }));
    }

    private void again() {
        if (content != null) {
            content.look(alsoHeard);
        }
    }

    private void loudness(Voice voice) {
        if (voice != null) {
            voice.volume(deaf ? 0 : 1);
        }
    }

    private String myName(Person other) {
        try {
            return teamSpeak().servers().get(other.server()).self().nickname();
        } catch (RuntimeException e) {
            return "";
        }
    }

    private void close() {
        if (tab != null) {
            looking.unsubscribe();
            tab.remove();
            tab = null;
            content = null;
        }
    }

    private void ask(String text, String no, String always, String yes, Consumer<String> answer) {
        if (question != null) {
            question.remove();
        }
        Panel[] mine = new Panel[1];
        Consumer<String> once = a -> {
            if (question == mine[0]) {
                question.remove();
                question = null;
                answer.accept(a);
            }
        };
        mine[0] = ui().window("Shadow call", 440, Question.height(text, List.of(), 440), () -> Question.of(440, text, no, always, yes, once));
        mine[0].onClosed(() -> once.accept(no));
        question = mine[0];
        question.show();
    }

    private void ring(Person from) {
        AudioClip clip = AudioClip.tone(660, 0.35);
        Runnable once = () -> EventQueue.invokeLater(() -> {
            if (shown == Calls.State.RINGING) {
                try {
                    tone = audio().play(teamSpeak().servers().get(from.server()), clip);
                } catch (RuntimeException e) {
                    logger().debug("Cannot ring: {}", e.toString());
                }
            }
        });
        once.run();
        ringing = timers().every(2.5, once);
    }

    private void silence() {
        if (ringing != null) {
            ringing.unsubscribe();
            ringing = null;
        }
        if (tone != null) {
            tone.stop();
            tone = null;
        }
    }

    // ---- TeamSpeak

    private final class TeamSpeakWorld implements Calls.World {
        @Override
        public void tell(Person to, String text) {
            try {
                Server server = teamSpeak().servers().get(to.server());
                talkServer = server;
                peers().sendTo(server.client(to.id()), text).onError(e -> logger().debug("Could not tell them: {}", e.getMessage()));
            } catch (RuntimeException e) {
                logger().debug("Could not tell them: {}", e.toString());
            }
        }

        @Override
        public boolean blocks(Person who) {
            return direct.blocks(who);
        }

        @Override
        public void expect(String id, Person who, Consumer<Line> handler) {
            direct.expect(KIND, id, who, handler);
        }

        @Override
        public void refuse(String id, Person who) {
            direct.refuse(KIND, id, who);
        }

        @Override
        public void connect(String id, Person who, Consumer<Line> handler) {
            direct.connect(KIND, id, who, handler);
        }

        @Override
        public void muteTeamSpeak() {
            ShadowModule.this.muteTeamSpeak("call");
        }

        @Override
        public void restoreTeamSpeak() {
            ShadowModule.this.restoreTeamSpeak("call");
        }

        @Override
        public void event(boolean bad, String text) {
            EventQueue.invokeLater(() -> {
                if (tab != null) {
                    tab.event(bad ? ServerPage.Tone.BAD : ServerPage.Tone.NORMAL, text);
                }
            });
        }

        @Override
        public Optional<Person> find(String uid) {
            return direct.find(uid);
        }

        @Override
        public void meet(Person by, Person who, Consumer<Boolean> answer) {
            if (direct.trusts(who)) {
                answer.accept(true);
                return;
            }
            String name = CallView.name(who.name());
            EventQueue.invokeLater(() -> ask(CallView.name(by.name()) + " adds " + name + " to the call.\n\nThis connects your computers directly too, so " + name
                    + " could see your IP address. Otherwise you leave the call.", "Leave the call", "", "Connect", a -> answer.accept(a.equals("Connect"))));
        }

        @Override
        public void said(Person who, String text) {
            EventQueue.invokeLater(() -> {
                if (content != null) {
                    content.said(who.name(), text);
                    play("CHAT_RECEIVED_MESSAGE_CLIENT");
                    if (call.isConnected()) {
                        calls.view().others().stream().filter(o -> o.who().uid().equals(who.uid())).findFirst()
                                .ifPresent(o -> events().post(new ShadowEvent.Message(call, call.other(o), ShadowSession.CHANNEL, false, text, null)));
                    }
                }
            });
        }

        @Override
        public long circles() {
            try { // a new call begins: the server may be gone before it ends
                Calls.View v = calls.view();
                var me = teamSpeak().servers().get(v.who().server()).self();
                callUid = me.uniqueId();
                callName = me.nickname();
            } catch (RuntimeException e) {
                logger().debug("The user is not known on that server any more: {}", e.toString());
            }
            callSigns.clear();
            return Room.nextNumber();
        }

        @Override
        public Voice voice(Voice.Way way) {
            return new Voice(way, 0, new JavaDevices(() -> device(true), () -> device(false)), logger());
        }
    }

    /** The name of TeamSpeak's device, empty if it uses the usual one. */
    private String device(boolean microphone) {
        Server server = talkServer;
        if (!teamSpeakDevices.get() || server == null) {
            return "";
        }
        try {
            var sdk = teamSpeak().sdk();
            String mode = microphone ? sdk.getCurrentCaptureMode(server.id()) : sdk.getCurrentPlayBackMode(server.id());
            String id = microphone ? sdk.getCurrentCaptureDeviceName(server.id()).result() : sdk.getCurrentPlaybackDeviceName(server.id()).result();
            for (String[] d : microphone ? sdk.getCaptureDeviceList(mode) : sdk.getPlaybackDeviceList(mode)) {
                if (d.length > 1 && (d[1].equals(id) || d[0].equals(id))) {
                    return d[0]; // name, ID
                }
            }
            return id;
        } catch (RuntimeException e) {
            logger().debug("TeamSpeak's sound device is not known: {}", e.toString());
            return "";
        }
    }
}
