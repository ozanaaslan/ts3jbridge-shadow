package com.github.ozanaaslan.ts3jbridge.shadow;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.ozanaaslan.ts3jbridge.api.log.Logger;
import com.github.ozanaaslan.ts3jbridge.api.ui.ServerPage;
import com.github.ozanaaslan.ts3jbridge.shadow.server.Running;
import java.io.PrintStream;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The real server with real clients; only TeamSpeak, the microphone and the speakers are made up. */
class ServerTest {

    private static final Logger LOG = (Logger) Proxy.newProxyInstance(Logger.class.getClassLoader(), new Class<?>[] {Logger.class}, (p, m, a) -> null);

    @TempDir
    Path folder;
    private final List<User> users = new ArrayList<>();
    private Running server;

    @AfterEach
    void stop() {
        users.forEach(u -> {
            u.room.close();
            u.thread.shutdownNow();
        });
        if (server != null) {
            server.close();
        }
    }

    /** Starts it, and reads the first privilege key from what it prints. */
    private String start(Path data, int port, String... more) {
        PrintStream out = System.out;
        var said = new java.io.ByteArrayOutputStream();
        System.setOut(new PrintStream(said, true));
        try {
            server = new Running(data, port, more);
        } finally {
            System.setOut(out);
        }
        Matcher m = Pattern.compile("    ([A-Za-z0-9_-]{24})\\s").matcher(said.toString());
        return m.find() ? m.group(1) : "";
    }

    private final class User implements Room.World, Voice.Devices {
        final ScheduledExecutorService thread = Executors.newSingleThreadScheduledExecutor();
        final Map<String, String> remembered;
        final List<String> chat = new CopyOnWriteArrayList<>();
        final List<String> events = new CopyOnWriteArrayList<>();
        final List<String> pokes = new CopyOnWriteArrayList<>();
        volatile List<ServerPage.Row> rows = List.of();
        volatile List<String> answers = List.of();
        volatile boolean teamSpeakMuted;
        volatile boolean silent;
        volatile double heard;
        volatile String copied = "";
        volatile boolean closed;
        final Room room;
        final List<String> tabs = new CopyOnWriteArrayList<>();
        final java.util.Set<String> open = java.util.concurrent.ConcurrentHashMap.newKeySet();
        final List<Path> pictures = new CopyOnWriteArrayList<>();
        final List<ShadowSession.Shared> files = new CopyOnWriteArrayList<>();
        final java.util.Set<String> blocked = java.util.concurrent.ConcurrentHashMap.newKeySet();
        final Path own = Files.createDirectories(folder.resolve("user" + users.size()));
        volatile Path chosen;
        volatile javax.swing.JComponent window;
        volatile Path banner;
        volatile String bannerLink = "";
        private Consumer<String> send;
        private java.util.function.BiConsumer<String, List<Path>> drop;
        private java.util.function.Predicate<String> click;
        private java.util.function.BiConsumer<String, String> drag;
        private Consumer<String> activate;
        private Consumer<String> top;

        User(String name, String password, String key, String teamSpeak, Map<String, String> remembered) throws Exception {
            this(name, password, key, teamSpeak, remembered, "127.0.0.1:" + server.port);
        }

        User(String name, String password, String key, String teamSpeak, Map<String, String> remembered, String address) throws Exception {
            this.remembered = remembered;
            Identity id = Identity.in(folder.resolve(users.size() + ".key"));
            room = thread.submit(() -> new Room(this, id, new Remote.Login(Address.of(address), name, password, key, teamSpeak))).get();
            thread.scheduleWithFixedDelay(room::look, 100, 100, TimeUnit.MILLISECONDS);
            users.add(this);
        }

        String texts() {
            return String.join(", ", rows.stream().map(ServerPage.Row::text).toList());
        }

        ServerPage.Row row(String text) {
            return rows.stream().filter(r -> r.text().equals(text)).findFirst().orElse(null);
        }

        /** Drags one row onto another one. */
        void drag(String from, String to) throws Exception {
            until(() -> row(from) != null && row(to) != null);
            drag.accept(row(from).id(), row(to).id());
        }

        /** Chooses this entry in the menu of this row; the answers are for the window that may come. */
        void choose(String row, String path, String... given) throws Exception {
            until(() -> row.isEmpty() || row(row) != null);
            answers = List.of(given);
            List<ServerPage.Item> items = room.menu(row.isEmpty() ? "" : row(row).id());
            String[] names = path.split(" > ");
            for (int i = 0; i < names.length; i++) {
                String wanted = names[i];
                ServerPage.Item item = items.stream().filter(x -> x.text().equals(wanted)).findFirst().orElse(null);
                assertTrue(item != null, () -> wanted + " is missing");
                items = item.more();
                if (i == names.length - 1) {
                    item.action().run();
                }
            }
            thread.submit(() -> { }).get();
            thread.submit(() -> { }).get();
        }

        void tell(Object... pairs) throws Exception {
            thread.submit(() -> room.tell(pairs)).get();
        }

        int group(String name) {
            return room.state().groups().stream().filter(g -> g.name().equals(name)).findFirst().orElseThrow().id();
        }

        boolean offers(String row, String entry) {
            return room.menu(row.isEmpty() ? "" : row(row).id()).stream().anyMatch(x -> x.text().equals(entry));
        }

        boolean read(String part) {
            return chat.stream().anyMatch(c -> c.contains(part));
        }

        @Override
        public void run(Runnable what) {
            if (!thread.isShutdown()) {
                thread.execute(what);
            }
        }

        @Override
        public void after(double seconds, Runnable what) {
            if (!thread.isShutdown()) {
                thread.schedule(what, (long) (seconds * 1000), TimeUnit.MILLISECONDS);
            }
        }

        @Override
        @SuppressWarnings("unchecked")
        public ServerPage page(String title) {
            return (ServerPage) Proxy.newProxyInstance(ServerPage.class.getClassLoader(), new Class<?>[] {ServerPage.class}, (p, m, a) -> {
                switch (m.getName()) {
                    case "setRows" -> rows = (List<ServerPage.Row>) a[0];
                    case "event" -> chat.add((String) a[1]);
                    case "setBanner" -> {
                        banner = (Path) a[0];
                        bannerLink = (String) a[1];
                    }
                    case "onActivate" -> activate = (Consumer<String>) a[0];
                    case "message" -> chat.add((a[0].equals("channel") ? "" : ((String) a[0]).matches("t\\d+") ? "in text, " : a[0].equals("") ? "to all, " : "privately, ") + a[1] + ": " + a[3]);
                    case "hasChat" -> {
                        return open.contains((String) a[0]);
                    }
                    case "earlier" -> {
                        int at = 0;
                        for (ServerPage.Earlier x : (List<ServerPage.Earlier>) a[1]) {
                            chat.add(at++, "log, " + x.name() + ": " + x.text());
                        }
                    }
                    case "clear" -> chat.removeIf(c -> c.startsWith("log, ") || c.startsWith("in text, "));
                    case "onTop" -> top = (Consumer<String>) a[0];
                    case "isInFront" -> {
                        return true;
                    }
                    case "openChat" -> {
                        open.add((String) a[0]);
                        if (((String) a[0]).startsWith("p")) {
                            tabs.add(a[0] + " " + a[2] + " " + a[3]);
                        }
                    }
                    case "picture" -> pictures.add((Path) a[1]);
                    case "onLink" -> click = (java.util.function.Predicate<String>) a[0];
                    case "onSend" -> {
                        java.util.function.BiConsumer<String, String> to = (java.util.function.BiConsumer<String, String>) a[0];
                        send = text -> to.accept("channel", text);
                    }
                    case "onFiles" -> drop = (java.util.function.BiConsumer<String, List<Path>>) a[0];
                    case "onDrag" -> drag = (java.util.function.BiConsumer<String, String>) a[0];
                    default -> { }
                }
                return p;
            });
        }

        @Override
        public String known(Address address) {
            return remembered.getOrDefault(address.toString(), "");
        }

        @Override
        public void remember(Address address, String fingerprint) {
            remembered.put(address.toString(), fingerprint);
        }

        @Override
        public void copy(String text) {
            copied = text;
        }

        @Override
        public Voice voice(Voice.Way way) {
            assertTrue(teamSpeakMuted, "muted before any sound is taken");
            return new Voice(way, Voice.SPEAKS, this, LOG);
        }

        @Override
        public short[] sound(String event) {
            return new short[0];
        }

        @Override
        public void teamSpeak(boolean muted) {
            teamSpeakMuted = muted;
        }

        @Override
        public void ask(String text, String yes, List<Question.Field> fields, Consumer<List<String>> answer) {
            chat.add("? " + text);
            List<String> given = answers;
            if (!given.isEmpty() && given.get(0).startsWith("@")) { // by what they are about; the others stay as they are
                Map<String, String> names = Map.of("@rankJoin", "Needed Rank: Enter", "@rankLook", "Needed Rank: See", "@name", "Name", "@topic", "Topic", "@limit", "Max Users", "@description", "Description", "@moderated", "Moderated", "@type", "Channel Type", "@main", "Default Channel", "@rankTalk", "Needed Rank: Talk");
                List<String> all = new ArrayList<>();
                for (Question.Field f : fields) {
                    String value = f.value();
                    for (int i = 0; i < given.size(); i += 2) {
                        if (given.get(i).equals("@password") ? f.secret() : f.label().startsWith(names.get(given.get(i)))) {
                            value = given.get(i + 1);
                        }
                    }
                    all.add(value);
                }
                given = all;
            }
            List<String> last = given;
            run(() -> answer.accept(last)); // later, as with a window
        }

        @Override
        public Runnable window(String title, int width, int height, java.util.function.Supplier<javax.swing.JComponent> content, Runnable closed) {
            java.awt.EventQueue.invokeLater(() -> {
                window = content.get();
                window.setSize(width, height);
            });
            return () -> window = null;
        }

        /** What is written in the window. */
        String words() throws Exception {
            StringBuilder all = new StringBuilder();
            java.awt.EventQueue.invokeAndWait(() -> words(window, all));
            return all.toString();
        }

        /** What is in the text fields of the window. */
        String fields() {
            List<String> all = new ArrayList<>();
            try {
                java.awt.EventQueue.invokeAndWait(() -> fields(window, all));
            } catch (InterruptedException | java.lang.reflect.InvocationTargetException e) {
                throw new IllegalStateException(e);
            }
            return String.join("|", all);
        }

        private void fields(java.awt.Component c, List<String> into) {
            if (c instanceof javax.swing.JTextField f) {
                into.add(f.getText());
            } else if (c instanceof java.awt.Container x) {
                for (java.awt.Component y : x.getComponents()) {
                    fields(y, into);
                }
            }
        }

        private void words(java.awt.Component c, StringBuilder into) {
            if (c instanceof javax.swing.JLabel l) {
                into.append(l.getText()).append('|');
            } else if (c instanceof javax.swing.AbstractButton b) {
                into.append(b.isSelected() ? "[x] " : "").append(b.getText()).append('|');
            }
            if (c instanceof java.awt.Container x) {
                for (java.awt.Component y : x.getComponents()) {
                    words(y, into);
                }
            }
        }

        @Override
        public void confirm(String teamSpeak, String member, Consumer<Boolean> answer) {
            answer.accept(true);
        }

        @Override
        public void post(ShadowEvent e) {
            String who = e instanceof ShadowEvent.ByPerson p ? " " + p.person().name() : "";
            if (e instanceof ShadowEvent.Message m) {
                m.file().ifPresent(files::add);
                who = (m.isOwn() ? " (own)" : "") + who;
            }
            events.add(e.eventName() + who + (e instanceof ShadowEvent.Message m ? " " + m.to() + " " + m.text() : ""));
        }

        @Override
        public Path folder() {
            return own;
        }

        @Override
        public void background(Runnable what) {
            Thread.ofVirtual().start(what);
        }

        @Override
        public double soundboard() {
            return 1;
        }

        @Override
        public boolean showsPictures() {
            return true;
        }

        @Override
        public boolean blocks(String member, String teamSpeak) {
            return blocked.contains(member);
        }

        @Override
        public void block(String member, boolean value) {
            if (value) {
                blocked.add(member);
            } else {
                blocked.remove(member);
            }
        }

        @Override
        public void choose(boolean pictures, Consumer<List<Path>> to) {
            to.accept(List.of(chosen));
        }

        @Override
        public java.util.Optional<Path> avatar() {
            return java.util.Optional.empty();
        }

        @Override
        public java.util.Optional<String> keep(Path file, String name) throws java.io.IOException {
            Files.copy(file, own.resolve("kept"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return java.util.Optional.of(name);
        }

        @Override
        public void follow(String link, String from) {
            pokes.add("follow " + link + " from " + from);
        }

        @Override
        public void poke(String text) {
            chat.add("window: " + text);
            pokes.add(text);
        }

        @Override
        public void closed(Room which) {
            closed = true;
        }

        @Override
        public Voice.Mic microphone() {
            return new Voice.Mic() {
                final int tone = 440 + 110 * Math.max(0, users.size() - 1); // the same one from two people could cancel itself out
                int n;

                @Override
                public boolean read(short[] sound) {
                    for (int i = 0; i < sound.length; i++) {
                        sound[i] = silent ? 0 : (short) (Math.sin(n++ * 2 * Math.PI * tone / 48000) * 8000);
                    }
                    return pause();
                }

                @Override
                public void close() { }
            };
        }

        @Override
        public Voice.Speaker speaker() {
            return new Voice.Speaker() {
                @Override
                public boolean write(short[] sound) {
                    double sum = 0;
                    for (short s : sound) {
                        sum += (double) s * s;
                    }
                    heard = Math.sqrt(sum / sound.length);
                    return pause();
                }

                @Override
                public void close() { }
            };
        }

        private boolean pause() {
            try {
                Thread.sleep(20);
                return true;
            } catch (InterruptedException e) {
                return false;
            }
        }
    }

    private void until(BooleanSupplier what) throws InterruptedException {
        for (int i = 0; i < 1000; i++) {
            if (what.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("timed out: " + users.stream().map(u -> u.texts() + " " + u.chat).toList());
    }

    private static String uid(char c) {
        return String.valueOf(c).repeat(27) + "=";
    }

    @Test
    void channelsRightsChatAndSound() throws Exception {
        String key = start(folder.resolve("data"), 0, "--shadow.password=open sesame");
        assertEquals(24, key.length());
        Map<String, String> memory = new HashMap<>();
        User stranger = new User("Eve", "wrong", "", "", new HashMap<>());
        until(() -> stranger.read("The password is wrong."));
        assertTrue(stranger.rows.isEmpty() && !stranger.teamSpeakMuted);

        User a = new User("Nova", "open sesame", key, uid('a'), memory);
        until(() -> a.row("Nova") != null && a.offers("", "Edit Virtual Server"));
        assertTrue(a.read("You are now in the group \"Server Admin\"."));
        User b = new User("Nova", "open sesame", key, uid('b'), new HashMap<>()); // same name, and the key again
        until(() -> b.row("Nova1") != null && b.read("does not exist or was used already") && a.row("Nova1") != null);
        assertFalse(b.offers("", "Edit Virtual Server") || b.offers("Lobby", "Edit Channel") || b.offers("Nova", "Ban Client"));

        // sound, both ways, over UDP
        until(() -> a.heard > 4000 && b.heard > 4000);
        until(() -> "UDP".equals(a.rows.get(0).info("Sound")) && a.row("Nova1").icon() == ServerPage.Icon.TALKING);
        a.silent = true;
        until(() -> b.heard < 10 && b.row("Nova").icon() == ServerPage.Icon.SILENT);
        a.silent = false;

        // channels
        a.choose("Lobby", "Create Sub-Channel", "@name", "Games", "@topic", "Fun", "@password", "secret", "@limit", "0", "@description", "", "@moderated", "");
        until(() -> b.row("Games") != null);
        assertEquals("Shadow server, Lobby, Nova, Nova1, Games", b.texts());
        assertEquals(2, b.row("Games").depth());
        b.choose("Games", "Switch to Channel", "guess");
        until(() -> b.read("The password of the channel is wrong."));
        a.choose("Games", "Switch to Channel");
        until(() -> b.texts().equals("Shadow server, Lobby, Nova1, Games, Nova"));
        until(() -> b.heard < 10 && a.heard < 10); // other channels are not heard
        a.send.accept("only here");
        a.choose("", "Message to Everybody", "to all <b>");
        until(() -> b.read("to all, Nova: to all <b>"));
        assertFalse(b.read("only here"));
        b.choose("Games", "Switch to Channel", "secret");
        until(() -> b.heard > 4000 && a.heard > 4000);
        // the other codec, at once for everybody
        assertTrue(a.room.state().opus());
        a.tell("t", "server", "codec", "adpcm");
        until(() -> !a.room.state().opus() && !b.room.state().opus());
        Thread.sleep(600);
        assertTrue(b.heard > 4000 && a.heard > 4000);
        a.tell("t", "server", "codec", "nonsense");
        a.tell("t", "server", "codec", "opus");
        until(() -> b.room.state().opus() && b.heard > 4000 && a.heard > 4000);
        b.send.accept("hello");
        until(() -> a.read("Nova1: hello"));

        // rights
        a.tell("t", "groupNode", "group", a.group("Everybody"), "node", "voice.speak", "on", false);
        until(() -> a.heard < 10 && b.heard > 4000);
        a.choose("Nova1", "Set Server Group > Moderator");
        until(() -> b.offers("Lobby", "Edit Channel") && "Moderator".equals(b.row("Nova1").info("Server Groups")));
        b.choose("Nova", "Kick Client from Server", "ha");
        until(() -> b.read("This person has a higher rank than you."));
        a.choose("Nova1", "Confirm TeamSpeak Identity");
        until(() -> b.row("Nova1").info("TeamSpeak Identity").equals(uid('b') + " (confirmed)"));

        // somebody else says they are b
        User c = new User("Mallory", "open sesame", "", uid('b'), new HashMap<>());
        until(() -> c.read("belongs to somebody else") && c.row("Mallory") != null);
        assertFalse(c.row("Mallory").info("TeamSpeak Identity") != null);
        a.choose("Mallory", "Ban Client > For ever", "Impostor");
        until(() -> c.read("You were banned from this server: Impostor") && c.rows.isEmpty() && !c.teamSpeakMuted);
        c.choose("", "Reconnect");
        until(() -> c.read("You are banned from this server: Impostor"));

        // the server starts again: everything is still there, and people come back by themselves
        int port = server.port;
        server.close();
        until(() -> a.read("The server was stopped.") && a.rows.isEmpty() && !a.teamSpeakMuted);
        assertEquals("", start(folder.resolve("data"), port, "--shadow.password=open sesame", "--shadow.udp=false"));
        until(() -> a.row("Nova") != null && b.row("Nova1") != null && a.row("Nova1") != null && a.row("Games") != null);
        assertTrue(a.offers("", "Edit Virtual Server") && b.offers("Lobby", "Edit Channel") && a.offers("", "Lift a Ban"));
        until(() -> b.heard > 4000 && b.rows.get(0).info("Sound").startsWith("Over the connection")); // without UDP too

        a.choose("", "Disconnect and Close");
        until(() -> a.closed && !a.teamSpeakMuted && b.rows.size() == 4);
        server.close();
        String saved = Files.readString(folder.resolve("data/shadow.mv.db"), java.nio.charset.StandardCharsets.ISO_8859_1);
        assertTrue(saved.contains("Moderator"));
        assertFalse(saved.contains("secret") || saved.contains(key) || saved.contains("only here"));

        // another certificate at the same address
        start(folder.resolve("other"), port);
        String before = memory.get("127.0.0.1:" + port);
        User again = new User("Nova", "", "", "", memory);
        until(() -> again.read("The certificate of this server is not the one from last time."));
        until(() -> again.row("Nova") != null); // this user trusts the new one
        assertNotEquals(before, memory.get("127.0.0.1:" + port));
    }

    @Test
    void whatPeopleDoEveryDay() throws Exception {
        String key = start(folder.resolve("data"), 0);
        User a = new User("Admin", "", key, "", new HashMap<>());
        until(() -> a.row("Admin") != null && a.offers("", "Edit Virtual Server"));
        User b = new User("Bo", "", "", "", new HashMap<>());
        until(() -> a.row("Bo") != null && b.row("Bo") != null && b.heard > 4000);

        a.choose("Bo", "Poke Client", "wake up");
        until(() -> b.read("window: \"Admin\" pokes you: wake up"));
        b.choose("Bo", "Set Away", "tea");
        until(() -> a.row("Bo [tea]") != null && a.row("Bo [tea]").icon() == ServerPage.Icon.AWAY);
        b.choose("Bo [tea]", "Set Online");
        until(() -> a.row("Bo") != null);
        b.choose("Bo", "Change Description", "Plays the drums");
        until(() -> "Plays the drums".equals(a.row("Bo").info("Description")));

        // a moderated channel, a temporary one below it, another default
        a.choose("", "Create Channel", "@name", "Stage", "@topic", "", "@password", "", "@limit", "0", "@description", "Concerts", "@moderated", "yes");
        until(() -> b.row("Stage") != null && "Yes".equals(b.row("Stage").info("Moderated")));
        b.drag("Bo", "Stage"); // drags themself
        a.drag("Admin", "Stage");
        until(() -> a.texts().equals("Shadow server, Lobby, Stage, Admin, Bo") && b.heard > 4000);
        until(() -> a.heard < 10);
        b.choose("Bo", "Request Talk Power");
        until(() -> a.read("\"Bo\" would like to talk") && a.row("Bo  (would like to talk)") != null);
        a.choose("Bo  (would like to talk)", "Grant Talk Power");
        until(() -> a.heard > 4000);
        a.choose("Bo", "Mute Client");
        until(() -> a.heard < 10);
        a.choose("Bo", "Mute Client");
        a.choose("Bo", "Kick Client from Channel", "sorry");
        until(() -> b.read("You were kicked from the channel by \"Admin\": sorry") && a.texts().equals("Shadow server, Lobby, Bo, Stage, Admin"));
        assertFalse(b.offers("Admin", "Move Client to Channel") || b.offers("Lobby", "Edit Channel"));
        b.drag("Admin", "Lobby");
        until(() -> b.read("You do not have the right to do this here (member.move)."));
        assertEquals("Shadow server, Lobby, Bo, Stage, Admin", b.texts());

        a.choose("Stage", "Create Sub-Channel", "@name", "Side", "@topic", "", "@password", "", "@limit", "0", "@description", "", "@moderated", "", "@type", "Temporary");
        until(() -> b.texts().equals("Shadow server, Lobby, Bo, Stage, Side, Admin")); // whoever makes it is in it
        a.drag("Bo", "Admin");
        until(() -> b.texts().equals("Shadow server, Lobby, Stage, Side, Admin, Bo"));
        a.drag("Admin", "Lobby");
        a.drag("Bo", "Lobby");
        until(() -> b.texts().equals("Shadow server, Lobby, Admin, Bo, Stage")); // it is gone
        a.drag("Lobby", "Stage");
        until(() -> b.texts().equals("Shadow server, Stage, Lobby, Admin, Bo"));
        a.choose("Lobby", "Delete Channel");
        until(() -> a.read("The default channel stays."));
        a.choose("Stage", "Edit Channel", "@name", "Stage", "@topic", "", "@password", "", "@limit", "0", "@description", "", "@moderated", "", "@main", "yes");
        until(() -> "Permanent, Default".equals(b.row("Stage").info("Properties")));
        a.choose("Lobby", "Delete Channel");
        until(() -> b.texts().equals("Shadow server, Stage, Admin, Bo") && a.heard > 4000);

        // what other modules get
        ShadowSession session = b.room;
        assertTrue(session.isServer() && session.isConnected());
        assertEquals("Bo", session.self().orElseThrow().name());
        assertEquals(List.of("Stage"), session.channels().stream().map(ShadowSession.Channel::name).toList());
        session.say("from a module");
        session.sayTo(session.people().stream().filter(p -> p.name().equals("Admin")).findFirst().orElseThrow(), "psst");
        until(() -> a.events.contains("Message Bo CHANNEL from a module") && a.events.contains("Message Bo PRIVATE psst"));
        assertEquals("Connected", a.events.get(0));
        assertTrue(a.events.containsAll(List.of("Joined Bo", "Moved Bo", "Moved Admin", "Talking Bo", "Talking Admin")), a.events.toString());
        assertTrue(b.events.contains("Poked Admin"));
        b.choose("", "Disconnect");
        until(() -> a.events.contains("Left Bo") && b.events.contains("Disconnected"));
        assertFalse(session.isConnected());
    }

    private static Path picture(Path to, String kind, int size) throws Exception {
        java.awt.image.BufferedImage p = new java.awt.image.BufferedImage(size, size / 2, java.awt.image.BufferedImage.TYPE_INT_RGB);
        for (int i = 0; i < size * size / 2; i++) {
            p.setRGB(i % size, i / size, i * 7919);
        }
        javax.imageio.ImageIO.write(p, kind, to.toFile());
        return to;
    }

    @Test
    void ranks() throws Exception {
        String key = start(folder.resolve("data"), 0);
        User a = new User("Admin", "", key, "", new HashMap<>());
        until(() -> a.row("Admin") != null && a.offers("", "Groups and Permissions"));
        User b = new User("Bo", "", "", "", new HashMap<>());
        User c = new User("Cy", "", "", "", new HashMap<>());
        until(() -> a.row("Bo") != null && a.row("Cy") != null && b.row("Cy") != null && c.row("Bo") != null);
        assertFalse(b.offers("", "Groups and Permissions"));

        // a group of one's own, between the others
        a.tell("t", "groupEdit", "name", "Band", "rank", 20, "prefix", "[Band]", "parent", a.group("Everybody"));
        until(() -> a.room.state().groups().stream().filter(g -> !g.channel()).map(Room.Group::name).toList().equals(List.of("Server Admin", "Moderator", "Band", "Everybody")));
        a.tell("t", "groupNode", "group", a.group("Band"), "node", "member.move", "on", true);
        a.choose("Bo", "Set Server Group > Band");
        until(() -> c.row("[Band] Bo") != null && "Band".equals(c.row("[Band] Bo").info("Server Groups")) && b.offers("Cy", "Move Client to Channel"));
        assertFalse(b.offers("Cy", "Ban Client"));

        // a moderator manages what is below, and gives only what they have
        a.choose("Cy", "Set Server Group > Moderator");
        until(() -> c.offers("", "Groups and Permissions") && c.offers("Admin", "Set Server Group"));
        c.tell("t", "groupNode", "group", c.group("Band"), "node", "server.edit", "on", true);
        until(() -> c.read("You do not have the right to do this (group.edit)."));
        a.tell("t", "groupNode", "group", a.group("Moderator"), "node", "group.edit", "on", true);
        until(() -> c.room.state().may("group.edit"));
        for (String node : List.of("server.edit", "*", "-server.edit", "made.up")) {
            c.chat.clear();
            c.tell("t", "groupNode", "group", c.group("Band"), "node", node, "on", true);
            until(() -> c.read("You can only give or forbid what you may do yourself"));
        }
        c.chat.clear();
        c.tell("t", "groupNode", "group", c.group("Moderator"), "node", "chat.*", "on", true);
        until(() -> c.read("You can only manage groups below your own."));
        c.chat.clear();
        c.tell("t", "groupEdit", "name", "Kings", "rank", 50);
        until(() -> c.read("The rank has to be below your own."));
        c.tell("t", "group", "who", a.room.state().you(), "group", c.group("Band"), "on", true);
        until(() -> c.read("This person does not have a lower rank than you."));
        c.tell("t", "group", "who", c.room.state().you(), "group", c.group("Server Admin"), "on", true);
        c.tell("t", "groupNode", "group", c.group("Band"), "node", "member.kick.*", "on", true);
        until(() -> b.offers("Cy", "Kick Client from Server"));
        b.choose("Cy", "Kick Client from Server", "");
        until(() -> b.read("This person has a higher rank than you."));
        c.tell("t", "groupNode", "group", c.group("Band"), "node", "nonsense..", "on", true);
        until(() -> c.read("This is no permission."));

        // only in one channel and those below it, for everybody, but not for admins
        a.choose("", "Create Channel", "@name", "Stage", "@topic", "", "@password", "", "@limit", "0", "@description", "", "@moderated", "");
        until(() -> b.row("Stage") != null);
        int stage = Integer.parseInt(b.row("Stage").id().substring(1));
        a.choose("Stage", "Create Sub-Channel", "@name", "Side", "@topic", "", "@password", "", "@limit", "0", "@description", "", "@moderated", "");
        until(() -> b.row("Side") != null);
        a.tell("t", "groupNode", "group", a.group("Everybody"), "node", stage + ":-channel.join", "on", true);
        until(() -> !b.room.state().may("channel.join", b.room.state().channels().get(1)));
        b.choose("Side", "Switch to Channel");
        until(() -> b.read("You do not have the right to do this here (channel.join)."));
        a.choose("Side", "Switch to Channel");
        until(() -> b.texts().endsWith("Side, Admin"));

        // for one person, stronger than their groups, and also when they are not here
        String cy = c.room.state().me().member();
        c.choose("", "Disconnect");
        until(() -> b.row("Cy") == null);
        a.choose("[Band] Bo", "Permissions");
        until(() -> a.window != null);
        until(() -> {
            try {
                return a.words().contains("[x] Band|") && a.words().contains("Speak|Allowed by Everybody|") && a.words().contains("Ban|Not allowed|");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        a.tell("t", "memberNode", "member", cy, "node", "-voice.speak", "on", true);
        a.tell("t", "group", "member", cy, "group", a.group("Moderator"), "on", false);
        c.choose("", "Reconnect");
        until(() -> c.row("Cy") != null && !c.room.state().may("voice.speak") && !c.room.state().may("member.ban") && b.row("Cy") != null);
        until(() -> b.heard < 10);
        a.tell("t", "memberNode", "member", cy, "node", "voice.speak", "on", true); // the other way round replaces it
        until(() -> b.heard > 4000);

        // the last admin stays one
        a.choose("Admin", "Set Server Group > Server Admin");
        until(() -> a.read("The last one in the highest group stays in it."));
        a.tell("t", "groupDelete", "group", a.group("Band"));
        until(() -> c.row("Bo") != null && !b.offers("Cy", "Move Client to Channel"));
        assertTrue(a.offers("", "Edit Virtual Server"));
    }

    @Test
    void ownersAndBanner() throws Exception {
        String key = start(folder.resolve("data"), 0);
        User a = new User("Admin", "", key, "", new HashMap<>());
        until(() -> a.row("Admin") != null && a.offers("", "Edit Virtual Server"));
        User b = new User("Bo", "", "", "", new HashMap<>());
        User c = new User("Cy", "", "", "", new HashMap<>());
        until(() -> b.row("Cy") != null && c.row("Bo") != null);

        // without the right for lasting channels it is a temporary one, and theirs
        b.choose("Lobby", "Create Channel", "@name", "Den", "@topic", "", "@password", "secret", "@limit", "0", "@description", "", "@moderated", "yes");
        until(() -> c.texts().equals("Shadow server, Lobby, Admin, Cy, Den, Bo") && "Bo".equals(c.row("Den").info("Owner")));
        assertEquals("Temporary, Password", c.row("Den").info("Properties"));
        assertTrue(b.offers("Den", "Edit Channel") && b.offers("Den", "Delete Channel") && !b.offers("Lobby", "Edit Channel"));
        assertFalse(c.offers("Den", "Edit Channel") || c.offers("Bo", "Kick Client from Channel"));
        c.answers = List.of("secret");
        c.drag("Cy", "Den");
        until(() -> c.texts().equals("Shadow server, Lobby, Admin, Den, Bo, Cy") && c.heard > 4000);
        until(() -> b.heard < 10);
        b.choose("Cy", "Grant Talk Power");
        until(() -> b.heard > 4000);
        assertFalse(b.offers("Cy", "Kick Client from Server"));
        b.choose("Cy", "Kick Client from Channel", "");
        until(() -> c.texts().equals("Shadow server, Lobby, Admin, Cy, Den, Bo"));
        a.answers = List.of(""); // may enter without the password
        a.drag("Admin", "Den");
        until(() -> b.texts().equals("Shadow server, Lobby, Cy, Den, Admin, Bo"));
        b.choose("Admin", "Kick Client from Channel", "");
        until(() -> b.read("This person has a higher rank than you."));
        b.choose("Admin", "Make Channel Owner");
        until(() -> "Admin".equals(b.row("Den").info("Owner")) && a.read("is yours now"));
        assertFalse(b.offers("Den", "Edit Channel"));

        // a lasting one keeps its owner when the server starts again
        a.choose("", "Create Channel", "@name", "Hall", "@topic", "", "@password", "", "@limit", "0", "@description", "", "@moderated", "");
        until(() -> b.row("Hall") != null);
        a.chosen = picture(folder.resolve("banner.png"), "png", 1600);
        a.choose("", "Banner > Set Banner");
        until(() -> b.banner != null && c.banner != null);
        assertEquals(250, javax.imageio.ImageIO.read(b.banner.toFile()).getHeight());
        until(() -> a.room.menu("").stream().anyMatch(i -> i.text().equals("Banner") && i.more().size() == 3));
        a.choose("", "Banner > Link", "javascript:alert(1)");
        until(() -> a.read("The link has to start with"));
        a.choose("", "Banner > Link", "https://example.com/band");
        until(() -> b.bannerLink.equals("https://example.com/band"));
        assertFalse(b.offers("", "Banner"));
        int port = server.port;
        server.close();
        start(folder.resolve("data"), port);
        until(() -> b.row("Hall") != null && "Admin".equals(b.row("Hall").info("Owner")) && b.row("Den") == null && a.row("Bo") != null
                && a.offers("", "Banner") && b.bannerLink.endsWith("band"));
        a.choose("", "Banner > Delete Banner");
        until(() -> b.banner == null && c.banner == null);
    }

    @Test
    void filesAvatarsAndPrivateChats() throws Exception {
        String key = start(folder.resolve("data"), 0, "--shadow.files.largest=1", "--shadow.files.space=4");
        User a = new User("Admin", "", key, "", new HashMap<>());
        until(() -> a.row("Admin") != null && a.offers("", "Edit Virtual Server"));
        User b = new User("Bo", "", "", "", new HashMap<>());
        User c = new User("Cy", "", "", "", new HashMap<>());
        until(() -> a.row("Bo") != null && b.row("Bo") != null && b.row("Cy") != null && c.row("Bo") != null);

        // a picture for the channel: with a link for everybody, and small in the chat
        Path gif = picture(folder.resolve("party time.gif"), "gif", 700);
        b.drop.accept("channel", List.of(gif));
        until(() -> a.pictures.size() == 1 && b.pictures.size() == 1 && c.pictures.size() == 1);
        String link = "https://127.0.0.1:" + server.port + "/files/" + a.files.get(0).id() + "/party%20time.gif";
        assertTrue(a.read("Bo: party time.gif (") && a.read(link) && b.read(link));
        assertEquals(320, javax.imageio.ImageIO.read(a.pictures.get(0).toFile()).getWidth());
        assertTrue(a.click.test(link)); // a click saves it, because browsers do not know the certificate
        until(() -> a.read("Saved as \"party time.gif\""));
        assertEquals(-1, Files.mismatch(gif, a.own.resolve("kept")));
        assertFalse(a.click.test("https://example.com/"));

        // what a browser gets
        var all = java.net.http.HttpClient.newBuilder().sslContext(Trust.context("", s -> { })).build();
        var got = all.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(link)).header("Range", "bytes=0-5").build(), java.net.http.HttpResponse.BodyHandlers.ofString());
        assertEquals("206 GIF89a image/gif nosniff", got.statusCode() + " " + got.body() + " " + got.headers().firstValue("content-type").orElse("") + " "
                + got.headers().firstValue("x-content-type-options").orElse(""));
        assertTrue(got.headers().firstValue("content-disposition").orElse("").startsWith("inline"));
        Path page = Files.writeString(folder.resolve("evil.html"), "<script>alert(1)</script>");
        b.room.share("channel", page, p -> { }).get(10, TimeUnit.SECONDS);
        until(() -> a.files.size() == 2);
        var html = all.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(a.room.link(a.files.get(1)))).build(), java.net.http.HttpResponse.BodyHandlers.ofString());
        assertEquals("application/octet-stream", html.headers().firstValue("content-type").orElse(""));
        assertTrue(html.headers().firstValue("content-disposition").orElse("").startsWith("attachment"));
        for (String bad : List.of("/files/x/y", "/files/..%2f..%2fshadow.mv.db/x", "/avatars/x")) {
            int code = all.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("https://127.0.0.1:" + server.port + bad)).build(), java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
            assertTrue(code == 404 || code == 400, bad + " " + code);
        }

        // limits
        b.drop.accept("channel", List.of(Files.write(folder.resolve("large.bin"), new byte[1_000_001]), folder));
        until(() -> b.read("which takes up to 1 MB") && b.read("Folders cannot be sent"));
        Path nearly = Files.write(folder.resolve("nearly.bin"), new byte[900_000]);
        b.drop.accept("channel", List.of(nearly));
        until(() -> b.read("There is no room on the server"));
        a.tell("t", "groupNode", "group", a.group("Everybody"), "node", "files.send", "on", false);
        until(() -> !b.offers("Admin", "Send File") && a.offers("Bo", "Send File"));

        // a private chat with a file, which the third one does not see
        a.chosen = nearly;
        a.choose("Bo", "Send File");
        until(() -> b.files.size() == 3 && b.read("privately, Admin: nearly.bin (900 KB)"));
        String chat = b.tabs.get(b.tabs.size() - 1);
        assertTrue(chat.endsWith(" Admin false"), chat); // a new tab, in the background
        b.room.say(chat.split(" ")[0], "thanks");
        until(() -> a.read("privately, Bo: thanks") && b.read("privately, Bo: thanks"));
        assertFalse(c.read("nearly") || c.read("thanks"));

        // avatars
        b.chosen = picture(folder.resolve("me.png"), "png", 1200);
        b.choose("Bo", "Avatar > Set Avatar");
        until(() -> c.row("Bo").picture() != null && b.row("Bo").picture() != null);
        assertEquals(200, javax.imageio.ImageIO.read(c.row("Bo").picture().toFile()).getWidth());

        // blocking
        c.choose("Bo", "Block Client");
        until(() -> c.row("Bo").picture() == null && "Blocked by you".equals(c.row("Bo").info("Volume Modifier")));
        b.send.accept("can you hear me");
        b.choose("Cy", "Poke Client", "knock knock");
        until(() -> a.read("can you hear me"));
        a.send.accept("the end");
        until(() -> c.read("the end"));
        assertFalse(c.read("can you hear me") || c.read("knock"));
        c.choose("Bo", "Block Client");
        until(() -> c.row("Bo").picture() != null);

        // the avatar stays when the server starts again, the files do not
        int port = server.port;
        server.close();
        start(folder.resolve("data"), port);
        until(() -> a.row("Bo") != null && a.row("Bo").picture() != null && a.offers("", "Edit Virtual Server"));
        assertThrows(java.util.concurrent.ExecutionException.class, () -> a.room.fetch(a.files.get(0), folder.resolve("x"), p -> { }).get(10, TimeUnit.SECONDS));
        try (var left = Files.list(folder.resolve("data/files"))) {
            assertEquals(0, left.count());
        }
        a.choose("Bo", "Delete Avatar");
        until(() -> b.row("Bo") != null && b.row("Bo").picture() == null);
    }

    /** A browser. */
    private final class Web implements AutoCloseable {
        final java.net.http.HttpClient http;
        String cookies = "";

        Web() throws Exception {
            var context = javax.net.ssl.SSLContext.getInstance("TLS");
            context.init(null, new javax.net.ssl.TrustManager[] {new javax.net.ssl.X509ExtendedTrustManager() {
                @Override public void checkClientTrusted(java.security.cert.X509Certificate[] c, String a) { }
                @Override public void checkServerTrusted(java.security.cert.X509Certificate[] c, String a) { }
                @Override public void checkClientTrusted(java.security.cert.X509Certificate[] c, String a, java.net.Socket s) { }
                @Override public void checkServerTrusted(java.security.cert.X509Certificate[] c, String a, java.net.Socket s) { }
                @Override public void checkClientTrusted(java.security.cert.X509Certificate[] c, String a, javax.net.ssl.SSLEngine s) { }
                @Override public void checkServerTrusted(java.security.cert.X509Certificate[] c, String a, javax.net.ssl.SSLEngine s) { }
                @Override public java.security.cert.X509Certificate[] getAcceptedIssuers() { return new java.security.cert.X509Certificate[0]; }
            }}, null);
            http = java.net.http.HttpClient.newBuilder().sslContext(context).version(java.net.http.HttpClient.Version.HTTP_1_1).build();
        }

        /** For waiting. */
        String quiet(String path) {
            try {
                return ask(path, null);
            } catch (Exception e) {
                return "";
            }
        }

        /** @return the number and the text */
        String ask(String path, String body, boolean own) throws Exception {
            var r = java.net.http.HttpRequest.newBuilder(java.net.URI.create("https://127.0.0.1:" + server.port + path)).header("Cookie", cookies);
            if (own) {
                r.header("X-Shadow", "1");
            }
            var answer = http.send((body == null ? r : r.POST(java.net.http.HttpRequest.BodyPublishers.ofString(body))).build(), java.net.http.HttpResponse.BodyHandlers.ofString());
            for (String c : answer.headers().allValues("set-cookie")) {
                assertTrue(c.contains("HttpOnly") && c.contains("SameSite=Strict") && c.contains("Secure"), c);
                cookies += (cookies.isEmpty() ? "" : "; ") + c.substring(0, c.indexOf(';'));
            }
            return answer.statusCode() + " " + answer.body();
        }

        String ask(String path, String body) throws Exception {
            return ask(path, body, true);
        }

        void login(User u) throws Exception {
            int before = u.pokes.size();
            assertTrue(ask("/api/login", "{}").startsWith("200"));
            until(() -> u.pokes.size() > before);
            Matcher m = Pattern.compile("[A-Z2-9]{4}-[A-Z2-9]{4}").matcher(u.pokes.get(before));
            assertTrue(m.find());
            assertTrue(ask("/api/code", "{\"code\":\"" + m.group().toLowerCase() + "\"}").startsWith("200"));
        }

        @Override
        public void close() {
            http.close();
        }
    }

    @Test
    void webPanel() throws Exception {
        String key = start(folder.resolve("data"), 0);
        User a = new User("Admin", "", key, "", new HashMap<>());
        until(() -> a.row("Admin") != null && a.offers("", "Edit Virtual Server"));
        User b = new User("Bo", "", "", "", new HashMap<>());
        until(() -> a.row("Bo") != null);
        try (Web w = new Web(); Web other = new Web()) {
            assertTrue(w.ask("/api/state", null).startsWith("401"));
            assertTrue(w.ask("/api/login", "{}", false).startsWith("403")); // from another page
            assertTrue(w.ask("/api/login", "{}").startsWith("200"));
            until(() -> a.pokes.size() == 1);
            assertTrue(b.pokes.isEmpty()); // may not use it
            for (int i = 0; i < 5; i++) {
                assertTrue(w.ask("/api/code", "{\"code\":\"AAAA-AAAA\"}").startsWith("403"));
            }
            assertTrue(w.ask("/api/code", "{\"code\":\"AAAA-AAAA\"}").startsWith("410"));
            w.cookies = "";
            w.login(a);
            assertTrue(other.ask("/api/state", null).startsWith("401"));
            String state = w.ask("/api/state", null);
            assertTrue(state.startsWith("200") && state.contains("\"myName\":\"Admin\"") && state.contains("\"Bo\""), state);
            assertTrue(w.ask("/api/act", "{\"t\":\"channel\",\"name\":\"From the web\"}", false).startsWith("403"));
            w.ask("/api/act", "{\"t\":\"channel\",\"name\":\"From the web\"}");
            until(() -> b.row("From the web") != null);
            w.ask("/api/act", "{\"t\":\"say\",\"to\":\"server\",\"text\":\"Hello from the web\"}");
            until(() -> b.chat.toString().contains("Hello from the web"));
            String bo = a.room.state().people().values().stream().filter(p -> p.name().equals("Bo")).findFirst().orElseThrow().member();
            b.tell("t", "report", "member", a.room.state().me().member(), "text", "He is too loud");
            until(() -> a.read("He is too loud"));
            until(() -> w.quiet("/api/log?kind=report&open=true").contains("He is too loud"));
            Matcher id = Pattern.compile("\"id\":(\\d+)").matcher(w.ask("/api/log?kind=report&open=true", null));
            assertTrue(id.find());
            assertTrue(w.ask("/api/reports/" + id.group(1), "{\"open\":false}").startsWith("200"));
            assertFalse(w.ask("/api/log?kind=report&open=true", null).contains("He is too loud"));
            assertTrue(w.ask("/api/stats?days=1", null).contains("\"rows\":[["));
            assertTrue(w.ask("/api/people/" + bo, null).contains("\"visits\":1"));
            w.ask("/api/act", "{\"t\":\"ban\",\"member\":\"" + bo + "\",\"minutes\":5,\"reason\":\"Test\"}");
            until(() -> a.row("Bo") == null);
            assertTrue(w.ask("/api/state", null).contains("\"reason\":\"Test\""));
            assertTrue(w.ask("/", null).startsWith("200") && w.ask("/api/logout", "{}").startsWith("200"));
            assertTrue(w.ask("/api/state", null).startsWith("401"));
        }
    }

    @Test
    void automations() throws Exception {
        String key = start(folder.resolve("data"), 0);
        User a = new User("Admin", "", key, "", new HashMap<>());
        until(() -> a.row("Admin") != null && a.offers("", "Edit Virtual Server"));
        try (Web w = new Web()) {
            w.login(a);
            w.ask("/api/act", "{\"t\":\"channel\",\"name\":\"Open a room\"}");
            until(() -> a.row("Open a room") != null);
            int door = a.room.state().channels().stream().filter(c -> c.name().equals("Open a room")).findFirst().orElseThrow().id();
            w.ask("/api/act", """
                    {"t":"rule","name":"Greeter","body":{"on":{"event":"join"},"steps":[
                    {"do":"add","name":"guests","text":"1"},
                    {"do":"if","a":"{visits}","is":"=","b":"1","then":[{"do":"say","to":"person","text":"Welcome {name}, you are guest {guests}"}],"else":[]}]}}""");
            w.ask("/api/act", "{\"t\":\"rule\",\"name\":\"Rooms\",\"body\":{\"on\":{\"event\":\"switch\",\"channel\":" + door + "},\"steps\":[{\"do\":\"room\",\"text\":\"Room of {name}\"}]}}");
            w.ask("/api/act", """
                    {"t":"rule","name":"Dice","body":{"on":{"event":"chat","starts":"!dice"},"code":
                    "var n = memory.get('n', 0) + 1; memory.set('n', n); server.say(event.name + ' rolls number ' + n, event.channel); try { server.kick(999, ''); } catch (e) { log('caught ' + e.message); } log(typeof java + typeof Packages + typeof __ask);"}}""");
            w.ask("/api/act", "{\"t\":\"rule\",\"name\":\"Endless\",\"body\":{\"on\":{\"event\":\"chat\",\"starts\":\"!loop\"},\"code\":\"while (true) { try { while (true) {} } catch (e) {} finally { continue; } }\"}}");
            until(() -> w.quiet("/api/rules").contains("Endless"));
            Thread.sleep(200);
            User b = new User("Bo", "", "", "", new HashMap<>());
            until(() -> b.read("Welcome Bo, you are guest 1"));
            b.choose("Open a room", "Switch to Channel");
            until(() -> a.row("Room of Bo") != null);
            assertEquals("Room of Bo", b.room.state().channels().stream().filter(c -> c.id() == b.room.state().me().channel()).findFirst().orElseThrow().name());
            b.send.accept("!dice");
            b.send.accept("!dice");
            until(() -> b.chat.toString().contains("Bo rolls number 2"));
            String rules = w.ask("/api/rules", null);
            assertTrue(rules.contains("undefinedundefinedundefined") && rules.contains("caught This person is not here"), rules);
            b.send.accept("!loop");
            until(() -> w.quiet("/api/rules").contains("computed longer"));
            assertTrue(a.texts().contains("Bo"));
            // someone who may only make automations gets no more rights through one
            int everybody = a.group("Everybody");
            for (String n : List.of("rules.edit", "web.login")) {
                w.ask("/api/act", "{\"t\":\"groupNode\",\"group\":" + everybody + ",\"node\":\"" + n + "\",\"on\":true}");
            }
            until(() -> b.room.state().may("rules.edit"));
            try (Web x = new Web()) {
                x.login(b);
                assertTrue(x.ask("/api/act", "{\"t\":\"rule\",\"name\":\"S\",\"body\":{\"on\":{\"event\":\"join\"},\"code\":\"1\"}}").contains("rules.script"));
                assertTrue(x.ask("/api/act", "{\"t\":\"rule\",\"name\":\"Kicker\",\"body\":{\"on\":{\"event\":\"test\"},\"steps\":[{\"do\":\"kick\"}]}}").contains("\"rule\""));
                until(() -> x.quiet("/api/rules").contains("Kicker"));
                Matcher id = Pattern.compile("\"id\":(\\d+),\"name\":\"Kicker\"").matcher(x.ask("/api/rules", null));
                assertTrue(id.find());
                Thread.sleep(200);
                assertTrue(x.ask("/api/rules/" + id.group(1) + "/run", "{}").startsWith("200"));
                until(() -> x.quiet("/api/rules").contains("member.kick.server"));
                assertTrue(a.row("Bo") != null);
                assertTrue(x.ask("/api/log", null).startsWith("403"));
            }
        }
    }

    @Test
    void bots() throws Exception {
        String key = start(folder.resolve("data"), 0);
        User a = new User("Admin", "", key, "", new HashMap<>());
        until(() -> a.row("Admin") != null && a.offers("", "Edit Virtual Server"));
        try (Web w = new Web()) {
            w.login(a);
            Matcher made = Pattern.compile("\"member\":\"(bot-[^\"]+)\",\"token\":\"(shadow_[^\"]+)\"").matcher(w.ask("/api/act", "{\"t\":\"bot\",\"name\":\"Radio\"}"));
            assertTrue(made.find());
            String id = made.group(1);
            java.util.function.BiFunction<String, String, java.net.http.HttpRequest> request = (path, body) -> {
                var r = java.net.http.HttpRequest.newBuilder(java.net.URI.create("https://127.0.0.1:" + server.port + path)).header("Authorization", "Bearer " + made.group(2));
                return (body == null ? r : r.POST(java.net.http.HttpRequest.BodyPublishers.ofString(body))).build();
            };
            var text = java.net.http.HttpResponse.BodyHandlers.ofString();
            assertTrue(w.http.send(request.apply("/api/state", null), text).body().contains("\"Admin\""));
            assertEquals(403, w.http.send(request.apply("/api/events", null), text).statusCode());
            assertTrue(w.http.send(request.apply("/api/act", "{\"t\":\"kick\",\"who\":1}"), text).body().contains("member.kick.server"));
            for (String n : List.of("bot.listen", "chat.server")) {
                w.ask("/api/act", "{\"t\":\"memberNode\",\"member\":\"" + id + "\",\"node\":\"" + n + "\",\"on\":true}");
            }
            List<String> heard = new CopyOnWriteArrayList<>();
            var stream = w.http.sendAsync(request.apply("/api/events", null), java.net.http.HttpResponse.BodyHandlers.ofLines());
            Thread reader = Thread.ofVirtual().start(() -> stream.join().body().forEach(heard::add));
            until(() -> heard.toString().contains("connected"));
            User b = new User("Bo", "", "", "", new HashMap<>());
            until(() -> heard.toString().contains("\"event\":\"join\"") && heard.toString().contains("\"name\":\"Bo\""));
            b.send.accept("not for bots"); // it has no bot.read
            w.http.send(request.apply("/api/act", "{\"t\":\"say\",\"to\":\"server\",\"text\":\"Now playing\"}"), text);
            until(() -> b.read("Radio: Now playing"));
            assertFalse(heard.toString().contains("not for bots"));
            assertTrue(w.ask("/api/act", "{\"t\":\"botDelete\",\"member\":\"" + id + "\"}").startsWith("200"));
            assertEquals(401, w.http.send(request.apply("/api/state", null), text).statusCode());
            until(() -> !reader.isAlive()); // its connection has ended
        }
    }

    @Test
    void iconsOfGroups() throws Exception {
        String key = start(folder.resolve("data"), 0);
        User a = new User("Admin", "", key, "", new HashMap<>());
        until(() -> a.row("Admin") != null && a.offers("", "Edit Virtual Server"));
        User b = new User("Bo", "", "", "", new HashMap<>());
        until(() -> a.row("Bo") != null);
        a.choose("", "Groups and Permissions");
        until(() -> a.room.desk() != null);
        a.chosen = folder.resolve("icon.png");
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(200, 100, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", a.chosen.toFile());
        a.room.desk().chooseIcon(a.group("Everybody"));
        until(() -> b.row("Bo").icons().size() == 1 && a.row("Bo").icons().size() == 1);
        assertTrue(b.row("Admin").icons().isEmpty()); // that is for people without another group
        a.room.desk().chooseIcon(a.group("Server Admin"));
        until(() -> b.row("Admin").icons().size() == 1);
        assertEquals(32, javax.imageio.ImageIO.read(b.row("Admin").icons().get(0).toFile()).getWidth());
        a.tell("t", "groupIconDelete", "group", a.group("Everybody"));
        until(() -> b.row("Bo").icons().isEmpty());
        b.tell("t", "upload", "number", 7, "name", "x", "size", 100, "icon", b.group("Everybody"));
        b.tell("t", "groupIconDelete", "group", b.group("Server Admin"));
        until(() -> b.read("(group.edit)"));
        assertEquals(1, b.row("Admin").icons().size());
    }

    @Test
    void onlyTheTwoCanRead() throws Exception {
        String key = start(folder.resolve("data"), 0);
        User a = new User("Admin", "", key, "", new HashMap<>());
        until(() -> a.row("Admin") != null && a.offers("", "Edit Virtual Server"));
        User b = new User("Bo", "", "", "", new HashMap<>());
        until(() -> a.row("Bo") != null && b.row("Admin") != null);

        // a private file: the server has neither its name nor what is in it
        a.chosen = Files.writeString(folder.resolve("plan for bo.txt"), "meet at the old mill ".repeat(500));
        a.choose("Bo", "Send File");
        until(() -> b.files.size() == 1);
        ShadowSession.Shared got = b.files.get(0);
        assertEquals("plan for bo.txt", got.name());
        assertEquals(Files.size(a.chosen), got.size());
        assertEquals(43, got.key().length());
        assertEquals(Files.readString(a.chosen), Files.readString(b.room.fetch(got, folder.resolve("got"), p -> { }).get(10, TimeUnit.SECONDS)));

        // in the channel the link is for browsers, so the server can read it, but it is not in the clear on its disk
        a.drop.accept("channel", List.of(a.chosen));
        until(() -> b.files.size() == 2);
        assertEquals("", b.files.get(1).key());
        assertEquals(Files.readString(a.chosen), Files.readString(b.room.fetch(b.files.get(1), folder.resolve("got2"), p -> { }).get(10, TimeUnit.SECONDS)));
        byte[] part = part(b.room.link(b.files.get(1)), 1000, 1040);
        assertEquals(Files.readString(a.chosen).substring(1000, 1041), new String(part, java.nio.charset.StandardCharsets.UTF_8));
        try (var on = Files.list(folder.resolve("data/files"))) {
            List<Path> all = on.toList();
            assertEquals(2, all.size());
            for (Path p : all) {
                assertFalse(Files.readString(p, java.nio.charset.StandardCharsets.ISO_8859_1).contains("old mill"));
            }
        }

        // for somebody who is not here
        String member = b.room.state().me().member();
        b.choose("", "Disconnect");
        until(() -> a.row("Bo") == null);
        a.choose("", "Offline Message", "nobody", "x");
        until(() -> a.read("This server does not know \"nobody\"."));
        a.choose("", "Offline Message", "bo", "the key is\nunder the mat");
        until(() -> a.read("\"Bo\" gets your message when they come.") && a.read("privately, Admin: the key is\nunder the mat"));
        a.room.say("p" + member, "and hurry");
        until(() -> a.read("privately, Admin: and hurry"));
        a.tell("t", "warn", "member", member, "text", "Too loud");
        int port = server.port;
        server.close();
        String saved = Files.readString(folder.resolve("data/shadow.mv.db"), java.nio.charset.StandardCharsets.ISO_8859_1);
        assertFalse(saved.contains("under the mat") || saved.contains("old mill") || saved.contains("plan for bo"));
        start(folder.resolve("data"), port);
        until(() -> a.row("Admin") != null);
        b.choose("", "Reconnect");
        until(() -> b.chat.stream().anyMatch(c -> c.matches("(?s)privately, Admin: \\(20.*\\) the key is\nunder the mat")) && b.read(") and hurry") && b.read("You were warned by \"Admin\": Too loud"));

        // what TeamSpeak has too
        a.choose("Bo", "Client Connection Info");
        until(() -> a.window != null && a.fields().contains("127.0.0.1"));
        assertTrue(a.fields().contains(member) && a.fields().contains("Shadow 0.1.0"), a::fields);
        b.choose("Admin", "Client Connection Info");
        until(() -> b.window != null && b.fields().contains("Shadow 0.1.0"));
        assertFalse(b.fields().contains("127.0.0.1"));
        b.choose("Admin", "Make a Complaint", "plays the same song");
        until(() -> a.read("\"Bo\" reports \"Admin\": plays the same song"));
        assertFalse(b.offers("Admin", "Warn Client") || b.offers("", "Change Slots"));
        a.choose("", "Edit Virtual Server", "New name", "", "word", "", "1");
        until(() -> "2 / 1".equals(b.rows.get(0).info("Current Clients")) && b.rows.get(0).text().equals("New name"));
        User c = new User("Cleo", "", "", "", new HashMap<>());
        until(() -> c.read("password"));
        User d = new User("Dan", "word", "", "", new HashMap<>());
        until(() -> d.read("full"));
    }

    private static byte[] part(String link, int from, int to) throws Exception {
        try (var client = java.net.http.HttpClient.newBuilder().sslContext(Trust.context("", x -> { })).build()) {
            var r = client.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(link)).header("Range", "bytes=" + from + "-" + to).build(), java.net.http.HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(206, r.statusCode());
            return r.body();
        }
    }

    @Test
    void slots() throws Exception {
        start(folder.resolve("one"), 0, "--shadow.slots=1");
        User a = new User("A", "", "", "", new HashMap<>());
        until(() -> a.row("A") != null);
        User b = new User("B", "", "", "", new HashMap<>());
        until(() -> b.read("full"));
        assertEquals("1 / 1", a.rows.get(0).info("Current Clients"));
        server.close();
        start(folder.resolve("any"), 0, "--shadow.slots=0");
        User c = new User("C", "", "", "", new HashMap<>());
        User d = new User("D", "", "", "", new HashMap<>());
        until(() -> c.row("D") != null && d.row("C") != null);
        assertEquals("2 / Unlimited", c.rows.get(0).info("Current Clients"));
    }

    /** What a module gets from others in a circle over the server. */
    private static final class Got {
        final com.github.ozanaaslan.ts3jbridge.direct.Circle circle;
        final List<String> joined = new CopyOnWriteArrayList<>();
        final List<String> data = new CopyOnWriteArrayList<>();
        volatile long bytes;

        Got(User u, String kind) {
            circle = u.room.circle(kind).orElseThrow();
            circle.onData((from, d) -> {
                bytes += d.length;
                data.add(from.name() + " " + (d.length < 50 ? new String(d, java.nio.charset.StandardCharsets.UTF_8) : d.length));
            }).onJoin(p -> joined.add(p.name()));
        }

        List<String> here() {
            return circle.people().stream().map(com.github.ozanaaslan.ts3jbridge.direct.Person::name).sorted().toList();
        }

        com.github.ozanaaslan.ts3jbridge.direct.Person who(String name) {
            return circle.people().stream().filter(p -> p.name().equals(name)).findFirst().orElseThrow();
        }

        void say(String text) {
            circle.send(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    private static short[] tone(int milliseconds) {
        short[] s = new short[48 * milliseconds];
        for (int i = 0; i < s.length; i++) {
            s[i] = (short) (9000 * Math.sin(i * 2 * Math.PI * 440 / 48000));
        }
        return s;
    }

    @Test
    void oneSoundboardForAll() throws Exception {
        Path data = folder.resolve("data");
        String key = start(data, 0, "--shadow.sounds.most=2", "--shadow.sounds.seconds=3");
        User a = new User("Admin", "", key, "", new HashMap<>());
        until(() -> a.row("Admin") != null && a.offers("", "Edit Virtual Server"));
        User b = new User("Bo", "", "", "", new HashMap<>());
        until(() -> b.row("Bo") != null && b.room.longestSound() == 3);
        b.silent = a.silent = true;
        assertTrue(b.room.may("sounds.play") && !b.room.may("sounds.edit") && a.room.may("sounds.edit"));
        assertThrows(Exception.class, () -> b.room.addSound("Mine", tone(200)).get(10, TimeUnit.SECONDS));
        a.room.addSound("Horn: <b>", tone(1500)).get(10, TimeUnit.SECONDS);
        until(() -> b.room.sounds().size() == 1);
        ShadowSession.Sound horn = b.room.sounds().get(0);
        assertEquals("Horn: <b> 1.5 Admin", horn.name() + " " + horn.seconds() + " " + horn.by());
        assertThrows(Exception.class, () -> a.room.addSound("Long", tone(4000)).get(10, TimeUnit.SECONDS));
        short[] got = b.room.sound(horn.id()).get(10, TimeUnit.SECONDS);
        assertEquals(1500 * 48, got.length);

        // everybody in the channel hears it, until it is stopped
        until(() -> a.heard < 10 && b.heard < 10);
        b.room.playSound(horn.id());
        until(() -> a.heard > 3000 && b.heard > 3000);
        b.room.stopSound();
        until(() -> a.heard < 10 && b.heard < 10);
        a.tell("t", "groupNode", "group", a.group("Everybody"), "node", "sounds.play", "on", false);
        until(() -> !b.room.may("sounds.play"));
        b.room.playSound(horn.id());
        Thread.sleep(300);
        assertTrue(a.heard < 10);

        // an own one, through the microphone
        var own = b.room.speak(tone(3000), 1).orElseThrow();
        until(() -> a.heard > 3000);
        assertTrue(own.isPlaying());
        own.stop();
        until(() -> a.heard < 10 && !own.isPlaying());

        a.room.renameSound(horn.id(), "Trumpet");
        until(() -> b.room.sounds().get(0).name().equals("Trumpet"));
        a.room.addSound("Second", tone(100)).get(10, TimeUnit.SECONDS);
        assertThrows(Exception.class, () -> a.room.addSound("Third", tone(100)).get(10, TimeUnit.SECONDS));
        int port = server.port;
        server.close();
        start(data, port);
        until(() -> b.room.sounds().size() == 2 && b.room.longestSound() == 30);
        a.room.removeSound(horn.id());
        until(() -> b.room.sounds().size() == 1 && b.room.sounds().get(0).name().equals("Second"));
    }

    @Test
    void whiteboardsStayOnTheServer() throws Exception {
        Path data = folder.resolve("data");
        String key = start(data, 0);
        User a = new User("Admin", "", key, "", new HashMap<>());
        until(() -> a.row("Admin") != null);
        User b = new User("Bo", "", "", "", new HashMap<>());
        until(() -> b.row("Admin") != null && a.row("Bo") != null);
        Got ga = new Got(a, "whiteboard");
        until(() -> ga.joined.contains("")); // the server itself
        var server0 = new com.github.ozanaaslan.ts3jbridge.direct.Person(ga.circle.server(), 0, "", "");
        java.util.function.BiConsumer<Got, String> draw = (g, t) -> g.circle.send(server0, t.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        draw.accept(ga, "?");
        until(() -> ga.data.contains(" Z"));
        draw.accept(ga, "E\none\t2\t5\t\t{\"a\":1}\nbad line\ntwo\t1\t1\tone\t{}");
        draw.accept(ga, "F\nx\timage/svg+xml\tdata:image/svg+xml;base64,AAAA");
        Got gb = new Got(b, "whiteboard");
        until(() -> gb.joined.contains("") && ga.here().equals(List.of("Bo")) && gb.here().equals(List.of("Admin")));
        draw.accept(gb, "?");
        until(() -> gb.data.equals(List.of(" E\none\t2\t5\t\t{\"a\":1}\ntwo\t1\t1\tone\t{}", " Z")));

        // the newer one stays, and whoever has the older one gets it
        draw.accept(gb, "E\none\t1\t5\t\t{}");
        until(() -> gb.data.size() == 3 && gb.data.get(2).equals(" E\none\t2\t5\t\t{\"a\":1}"));
        draw.accept(gb, "E\none\t3\t5\t\t{\"b\":2}");
        draw.accept(gb, "P\n1\t2");
        until(() -> ga.data.equals(List.of(" Z", "Bo E\none\t3\t5\t\t{\"b\":2}", "Bo P\n1\t2")));

        int port = server.port;
        server.close();
        start(data, port);
        until(() -> b.row("Admin") != null && b.room.circle("whiteboard").isPresent() && b.room.isConnected());
        Got again = new Got(b, "whiteboard");
        until(() -> again.joined.contains(""));
        draw.accept(again, "?");
        until(() -> again.data.contains(" Z"));
        assertEquals(" E\none\t3\t5\t\t{\"b\":2}\ntwo\t1\t1\tone\t{}", again.data.get(0));
    }

    @Test
    void passwordsEncryptTheChannel() throws Exception {
        String key = start(folder.resolve("data"), 0);
        User a = new User("Admin", "", key, "", new HashMap<>());
        until(() -> a.row("Admin") != null && a.offers("", "Edit Virtual Server"));
        User b = new User("Bo", "", "", "", new HashMap<>());
        User c = new User("Cy", "", "", "", new HashMap<>());
        until(() -> c.row("Bo") != null && c.row("Cy") != null && a.row("Cy") != null && b.heard > 4000);
        a.choose("", "Create Channel", "@name", "Vault", "@topic", "", "@password", "sesame", "@limit", "0", "@description", "", "@moderated", "");
        until(() -> b.row("Vault") != null && a.row("Vault") != null);
        Room.Space vault = b.room.state().channels().get(1);
        assertTrue(vault.locked() && vault.salt().length() == 22);

        // with the password, and only with it
        a.choose("Vault", "Switch to Channel");
        b.choose("Vault", "Switch to Channel", "guess");
        until(() -> b.read("The password of the channel is wrong."));
        assertEquals(1, b.chat.stream().filter(x -> x.contains("password of the channel is wrong")).count());
        b.choose("Vault", "Switch to Channel", "sesame");
        until(() -> b.room.state().me().channel() == vault.id() && a.read("is encrypted with its password") && b.read("is encrypted with its password"));
        until(() -> a.heard > 4000 && b.heard > 4000);
        assertFalse(b.room.state().me().keyless());

        // somebody who is moved into it without knowing it
        c.answers = List.of("wrong one");
        a.choose("Cy", "Move Client to own Channel");
        until(() -> c.read("Without its password you hear nothing here") && c.read("The password of the channel is wrong."));
        until(() -> a.row("Cy").info("Encryption") != null);
        Thread.sleep(700);
        assertTrue(c.heard < 10, "hears " + c.heard);
        a.send.accept("only for us");
        until(() -> b.read("in the channel, Admin: only for us") || b.read("only for us"));
        c.send.accept("let me in");
        until(() -> c.read("Enter its password first"));
        c.tell("t", "chat", "to", "channel", "text", "in the open");
        until(() -> c.read("was not, so it was not passed on"));
        assertFalse(c.read("only for us") || b.read("let me in") || b.read("in the open"));

        // files and what modules send
        Path file = Files.writeString(folder.resolve("plan.txt"), "the plan");
        a.room.share(ShadowSession.CHANNEL, file, p -> { }).get(10, TimeUnit.SECONDS);
        until(() -> !b.files.isEmpty());
        assertFalse(b.files.get(0).key().isEmpty());
        assertEquals("the plan", Files.readString(b.room.fetch(b.files.get(0), folder.resolve("got"), p -> { }).get(10, TimeUnit.SECONDS)));
        assertTrue(c.files.isEmpty());
        Got ga = new Got(a, "video");
        Got gb = new Got(b, "video");
        Got gc = new Got(c, "video");
        until(() -> ga.joined.size() == 2 && gb.joined.size() == 2 && gc.joined.size() == 2);
        ga.circle.send("picture".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        gc.circle.send("in the open".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        until(() -> !gb.data.isEmpty());
        Thread.sleep(300);
        assertTrue(gb.data.size() == 1 && gb.data.get(0).endsWith("picture") && ga.data.isEmpty() && gc.data.isEmpty());
        assertFalse(b.room.may("whiteboard.use"));

        // later with it
        c.choose("Vault", "Enter Password", "sesame");
        until(() -> c.heard > 4000 && a.row("Cy").info("Encryption") == null);
        a.send.accept("welcome");
        until(() -> c.read("welcome"));

        // the server cannot simply go on in the open
        c.answers = List.of();
        b.answers = List.of();
        a.tell("t", "channel", "channel", vault.id(), "password", "");
        until(() -> b.read("? The channel \"Vault\" is not encrypted any more") && b.heard > 4000 && b.room.may("whiteboard.use"));

        // a password from a bot, which lets the server do it
        a.tell("t", "channel", "name", "Bots", "parent", 0, "password", "pass w\u00f6rd");
        until(() -> b.row("Bots") != null);
        b.choose("Bots", "Switch to Channel", "pass w\u00f6rd");
        until(() -> b.room.state().me().channel() != vault.id() && b.chat.stream().filter(x -> x.contains("is encrypted with its password")).count() == 2);
        ChannelKey one = new ChannelKey("p", "AAAAAAAAAAAAAAAAAAAAAA");
        byte[] sealed = one.sealSound("me", new byte[] {1, 2, 3});
        assertArrayEquals(new byte[] {1, 2, 3}, new ChannelKey("p", "AAAAAAAAAAAAAAAAAAAAAA").openSound("me", sealed));
        assertThrows(java.security.GeneralSecurityException.class, () -> one.openSound("you", sealed));
        assertThrows(java.security.GeneralSecurityException.class, () -> new ChannelKey("q", "AAAAAAAAAAAAAAAAAAAAAA").openSound("me", sealed));
    }

    @Test
    void videosAndMoreOverTheServer() throws Exception {
        String key = start(folder.resolve("data"), 0, "--shadow.video=8000");
        User a = new User("Admin", "", key, "", new HashMap<>());
        until(() -> a.row("Admin") != null && a.offers("", "Edit Virtual Server"));
        User b = new User("Bo", "", "", "", new HashMap<>());
        User c = new User("Cy", "", "", "", new HashMap<>());
        until(() -> c.row("Bo") != null && c.row("Cy") != null && a.row("Cy") != null);
        assertEquals(8000, b.room.video());

        Got ga = new Got(a, "video");
        Got gb = new Got(b, "video");
        Got gc = new Got(c, "video");
        Got other = new Got(c, "board");
        until(() -> ga.here().equals(List.of("Bo", "Cy")) && gb.here().equals(List.of("Admin", "Cy")) && gc.here().equals(List.of("Admin", "Bo")));
        assertTrue(ga.circle.once() && ga.circle.server() < 0 && other.here().isEmpty());
        assertTrue(a.room.circle("video").orElseThrow() == ga.circle);
        ga.circle.offer();
        until(ga.circle::isOffering);

        ga.say("all");
        until(() -> gb.data.contains("Admin all") && gc.data.contains("Admin all"));
        ga.circle.send(List.of(ga.who("Cy")), new byte[3_000_000]); // in many parts
        until(() -> gc.data.contains("Admin 3000000"));
        ga.say("then");
        until(() -> gb.data.contains("Admin then"));
        assertFalse(gb.data.contains("Admin 3000000") || !other.data.isEmpty() || !ga.data.isEmpty());

        // not faster than allowed: 12000 kbit/s with what is around the video, and three seconds of it at once
        long begin = System.nanoTime();
        for (int i = 0; i < 60; i++) {
            gb.circle.send(new byte[100_000]);
        }
        until(() -> gc.bytes >= 9_000_000);
        double seconds = (System.nanoTime() - begin) / 1e9;
        assertTrue(seconds > 0.6 && seconds < 5, () -> "took " + seconds);

        // another channel is another circle
        a.choose("Lobby", "Create Sub-Channel", "@name", "Games", "@topic", "", "@password", "", "@limit", "0", "@description", "", "@moderated", "");
        until(() -> c.row("Games") != null);
        c.choose("Games", "Switch to Channel");
        until(() -> gc.here().isEmpty() && ga.here().equals(List.of("Bo")));
        assertFalse(gc.circle.isOffering());
        Got moved = new Got(c, "video");
        assertTrue(moved.circle != gc.circle);
        int before = moved.data.size();
        ga.say("only here");
        until(() -> gb.data.contains("Admin only here"));
        assertEquals(before, moved.data.size());
        c.choose("Lobby", "Switch to Channel");
        until(() -> c.room.self().orElseThrow().channel() == a.room.self().orElseThrow().channel());
        Got back = new Got(c, "video");
        until(() -> back.here().equals(List.of("Admin", "Bo")) && ga.joined.size() == 3 && ga.joined.get(2).equals("Cy"));

        // blocked people are not there
        c.choose("Bo", "Block Client");
        until(() -> back.here().equals(List.of("Admin")));
        gb.say("psst");
        until(() -> ga.data.contains("Bo psst"));
        assertFalse(back.data.contains("Bo psst"));

        // without the right to share there is only a little
        a.tell("t", "groupNode", "group", a.group("Everybody"), "node", "video.share", "on", false);
        until(() -> b.room.video() == 0 && a.room.video() == 8000);

        gb.circle.close();
        until(() -> ga.here().equals(List.of("Cy")));
        c.room.close();
        until(() -> ga.here().isEmpty());
    }

    private static boolean may(User u, String node, String chat) {
        Room.State s = u.room.state();
        return s.may(node, s.channels().stream().filter(c -> ("t" + c.id()).equals(chat)).findFirst().orElseThrow());
    }

    /** Whether this group counts for them in this channel, by what they may do there. */
    private static boolean may(User u, String node, int channel) {
        return u.room.state().channels().stream().filter(c -> c.id() == channel).allMatch(c -> u.room.state().may(node, c));
    }

    @Test
    void aServerFromATemplate() throws Exception {
        Path place = Files.createDirectories(folder.resolve("template"));
        var picture = new java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        javax.imageio.ImageIO.write(picture, "png", place.resolve("staff.png").toFile());
        String good = """
                { // comments are fine
                  "name": "Our place", "welcome": "Hello", "slots": 20, "banner": "staff.png",
                  "groups": [
                    {"name": "Boss", "rank": 90, "permissions": ["*"]},
                    {"name": "Staff", "rank": 50, "icon": "staff.png", "inherits": "Regular", "permissions": ["member.confirm", "member.kick.*", "group.give"]},
                    {"name": "Regular", "rank": 10, "permissions": ["channel.create.temporary"], "gives": ["Silent"]},
                    {"name": "Guest", "everybody": true, "permissions": ["chat.*", "voice.speak", "channel.join"]},
                    {"name": "Silent", "rank": 1, "permissions": ["quiet.*"]},
                    {"name": "Keeper", "rank": 20, "channel": true, "icon": "staff.png", "permissions": ["channel.edit", "member.kick.channel", "group.give", "channel.join", "channel.look"]},
                    {"name": "Out", "rank": 5, "channel": true, "permissions": ["-channel.join"]}
                  ],
                  "channels": [
                    {"name": "[cspacer1]Rooms"},
                    {"name": "Hall", "main": true},
                    {"name": "Office", "icon": "staff.png", "description": "The plan", "permissions": {
                      "Guest": ["-channel.join", "-channel.look", "-channel.description"], "Staff": ["channel.join", "channel.look", "channel.description"]},
                      "channels": [{"name": "Desk", "password": "x"}]},
                    {"name": "Garden"},
                    {"name": "Attic", "rankJoin": 10, "rankLook": 50, "rankTalk": 50, "description": "Dust", "channels": [{"name": "Trunk"}, {"name": "Shelf", "rankJoin": 50, "permissions": {"Regular": ["channel.join"]}}]}
                  ],
                  "people": [
                    {"teamSpeak": "%s", "name": "Old Boss", "groups": ["Boss"]},
                    {"teamSpeak": "%s", "name": "Old Bo", "about": "Was here before", "groups": ["Regular", "Silent"], "channels": {"Garden": "Keeper"}},
                  ],
                  "bans": [{"teamSpeak": "%s", "name": "Eve", "reason": "Noise"}]
                }""".formatted(uid('a'), uid('b'), uid('e'));
        Path file = place.resolve("template.json");
        for (String[] wrong : new String[][] {{"\"Hall\", \"main\": true", "\"Hall\"", "main"}, {"\"Regular\", \"rank\"", "\"Regular\", \"rnk\"", "rnk"}, {"\"Garden\": \"Keeper\"", "\"Gardn\": \"Keeper\"", "Gardn"},
                {"\"icon\": \"staff.png\", \"inherits\"", "\"icon\": \"../x.png\", \"inherits\"", "../x.png"}}) {
            Files.writeString(file, good.replace(wrong[0], wrong[1]));
            Throwable e = assertThrows(RuntimeException.class, () -> start(folder.resolve("wrong"), 0, "--shadow.template=" + file));
            while (e.getCause() != null && !String.valueOf(e.getMessage()).startsWith("The template")) {
                e = e.getCause();
            }
            assertTrue(e.getMessage().contains(wrong[2]), e.getMessage());
        }
        start(folder.resolve("example"), 0, "--shadow.template=" + Path.of("../docker/setup/template.json").toAbsolutePath().normalize()); // the one for everybody
        server.close();
        Files.writeString(file, good);
        String key = start(folder.resolve("data"), 0, "--shadow.template=" + file);

        User a = new User("Admin", "", key, uid('a'), new HashMap<>());
        until(() -> a.row("Admin") != null && a.offers("", "Edit Virtual Server"));
        assertEquals("Our place", a.room.state().name());
        assertEquals(20, a.room.state().slots());
        assertEquals(ServerPage.Icon.SPACER, a.row("[cspacer1]Rooms").icon());
        until(() -> a.row("Office").icons().size() == 1);
        User eve = new User("Eve", "", "", uid('e'), new HashMap<>());
        until(() -> eve.read("banned"));

        // groups from before come once the identity is confirmed, and only from somebody above them
        User b = new User("Bo", "", "", uid('b'), new HashMap<>());
        until(() -> b.row("Bo") != null && a.row("Bo") != null && b.read("Welcome back, Old Bo") && a.read("has the TeamSpeak identity of"));
        assertEquals("Regular, Silent (once the identity is confirmed)", a.row("Bo").info("Groups From Before"));
        assertFalse(b.row("Bo").info("Groups From Before") != null);
        assertFalse(b.offers("", "Create Channel"));
        int bo = b.room.state().you();
        a.tell("t", "confirm", "who", bo, "on", true);
        until(() -> "Regular, Silent".equals(b.row("Bo").info("Server Groups")) && "Was here before".equals(b.row("Bo").info("Description")));
        a.choose("Admin", "Confirm Own TeamSpeak Identity");
        until(() -> a.room.state().me().confirmed());

        // a channel that asks for a rank
        int attic = Integer.parseInt(b.row("Attic").id().substring(1));
        int trunk = Integer.parseInt(b.row("Trunk").id().substring(1));
        int shelf = Integer.parseInt(b.row("Shelf").id().substring(1));
        User d = new User("Di", "", "", "", new HashMap<>());
        until(() -> d.row("Attic") != null && d.row("Di") != null);
        assertTrue(may(b, "channel.join", attic) && may(b, "channel.join", trunk) && may(b, "channel.join", shelf) && !may(b, "channel.look", attic));
        assertFalse(may(d, "channel.join", attic) || may(d, "channel.join", trunk) || may(d, "channel.join", shelf));
        assertEquals("Enter: 10, See who is in it: 50, Talk: 50", d.row("Attic").info("Needed Rank"));
        d.activate.accept("c" + trunk);
        until(() -> d.read("This channel needs rank 10 or higher (channel.join)."));
        b.activate.accept("c" + attic);
        a.activate.accept("c" + attic);
        until(() -> a.room.state().me().channel() == attic && b.room.state().me().channel() == attic);
        until(() -> b.heard > 4000 && a.heard < 10 && b.offers("Bo", "Request Talk Power") && !a.offers("Admin", "Request Talk Power"));
        a.choose("Attic", "Edit Channel", "@rankJoin", "0", "@rankLook", "0", "@rankTalk", "10");
        until(() -> a.heard > 4000 && may(d, "channel.join", trunk) && !may(d, "channel.join", shelf) && !b.offers("Bo", "Request Talk Power"));
        assertFalse(d.offers("Attic", "Edit Channel"));
        a.tell("t", "channel", "channel", attic, "rankJoin", 91);
        until(() -> a.read("You can only ask for ranks up to your own, 90."));
        a.choose("Attic", "Delete Channel");
        d.room.close();
        until(() -> a.row("Attic") == null && a.row("Di") == null && a.room.state().me().channel() == b.room.state().me().channel());

        // quiet: nobody pokes or writes without the right, except as an answer
        User c = new User("Cy", "", "", "", new HashMap<>());
        until(() -> c.row("Cy") != null && c.row("Bo") != null && c.row("Bo").info("Quiet") != null);
        c.tell("t", "poke", "who", bo, "text", "hey");
        until(() -> c.read("wants quiet and cannot be poked"));
        c.room.say("p" + b.room.state().me().member(), "hey you");
        until(() -> c.read("wants quiet and gets no messages"));
        a.tell("t", "poke", "who", bo, "text", "important");
        until(() -> !b.pokes.isEmpty());
        assertEquals(1, b.pokes.size());
        b.room.say("p" + c.room.state().me().member(), "what is it?");
        until(() -> c.read("what is it?"));
        c.room.say("p" + b.room.state().me().member(), "nothing");
        until(() -> b.read("nothing"));

        // only the group that they may give
        b.tell("t", "group", "who", c.room.state().you(), "group", b.group("Silent"), "on", true);
        until(() -> c.row("Cy").info("Quiet") != null);
        b.tell("t", "group", "who", c.room.state().you(), "group", b.group("Silent"), "on", false);
        until(() -> c.row("Cy").info("Quiet") == null);

        // who may not look into a channel does not learn who is there, nor what it is for
        assertEquals("Not visible to you", c.row("Office").info("Description"));
        assertEquals("", c.row("Office").description());
        assertEquals("The plan", a.row("Office").description());
        a.activate.accept(a.row("Office").id());
        until(() -> a.room.state().me().channel() == Integer.parseInt(a.row("Office").id().substring(1)) && c.row("Admin") == null);
        assertEquals("Not visible to you", c.row("Office").info("Current Clients"));
        until(() -> c.read("went to a channel that you cannot look into"));
        assertFalse(c.read("Office"));
        c.activate.accept(c.row("Office").id());
        until(() -> c.read("(channel.join)"));

        // a group in one channel counts only there and below
        int garden = Integer.parseInt(b.row("Garden").id().substring(1));
        assertTrue(may(b, "channel.edit", garden));
        assertFalse(b.room.state().may("channel.edit"));
        b.activate.accept(b.row("Garden").id());
        c.activate.accept(c.row("Garden").id());
        until(() -> b.row("Bo").icons().size() == 1 && "Keeper".equals(c.row("Bo").info("Channel Group")) && b.room.state().people().values().stream().filter(g -> g.channel() == garden).count() == 2);
        assertFalse(c.offers("Bo", "Set Channel Group"));
        b.tell("t", "group", "who", c.room.state().you(), "group", b.group("Regular"), "on", true);
        until(() -> b.read("(group.give)"));
        b.choose("Cy", "Set Channel Group > Out");
        until(() -> !may(c, "channel.join", garden));
        b.choose("Cy", "Kick Client from Channel", "");
        until(() -> c.read("You were kicked from the channel") && c.room.state().me().channel() != garden);
        c.activate.accept(c.row("Garden").id());
        until(() -> c.chat.stream().filter(x -> x.contains("(channel.join)")).count() == 2);
        b.tell("t", "channelGroup", "who", c.room.state().you(), "channel", garden, "group", b.group("Keeper"));
        until(() -> b.read("is not below your own in this channel"));

        // all of it is still there afterwards, and the template does not count again
        int port = server.port;
        server.close();
        Files.writeString(file, "broken");
        assertEquals("", start(folder.resolve("data"), port, "--shadow.template=" + file));
        until(() -> c.room.state() != null && c.row("Garden") != null && !may(c, "channel.join", garden) && a.row("Admin") != null);
        a.choose("Garden", "Delete Channel");
        until(() -> c.row("Garden") == null && b.row("Garden") == null);
    }

    @Test
    void channelsOnlyForWriting() throws Exception {
        String key = start(folder.resolve("data"), 0);
        User a = new User("Admin", "", key, "", new HashMap<>());
        until(() -> a.row("Admin") != null && a.offers("", "Edit Virtual Server"));
        User b = new User("Bo", "", "", "", new HashMap<>());
        until(() -> b.row("Bo") != null && a.row("Bo") != null);
        a.choose("", "Create Channel", "@name", "News", "@topic", "", "@password", "", "@limit", "0", "@description", "", "@moderated", "", "@type", "Permanent, only text");
        until(() -> b.row("News") != null && b.row("News").icon() == ServerPage.Icon.CHANNEL_TEXT);
        String news = "t" + b.row("News").id().substring(1);

        // a double click only opens it
        b.activate.accept(b.row("News").id());
        until(() -> b.open.contains(news) && b.read("Nothing was written here yet."));
        assertEquals("Shadow server, Lobby, Admin, Bo, News", b.texts());
        b.tell("t", "join", "channel", a.room.state().channels().get(1).id());
        until(() -> b.read("only for writing"));
        assertEquals("Shadow server, Lobby, Admin, Bo, News", b.texts());

        for (String s : List.of("one", "two", "three", "four")) {
            b.room.say(news, s);
        }
        until(() -> b.read("in text, Bo: four")); // it came back, also for the writer
        until(() -> a.row("News  (4 new)") != null);
        assertFalse(a.read("four"));
        a.activate.accept(a.row("News  (4 new)").id());
        until(() -> a.read("log, Bo: one") && a.read("log, Bo: four") && a.row("News") != null);
        a.room.say(news, "hello");
        until(() -> b.read("in text, Admin: hello") && a.read("in text, Admin: hello"));

        // there is more than what fits at once: it comes when the user scrolls up
        String admin = a.room.state().me().member();
        server.write(Integer.parseInt(news.substring(1)), admin, "Admin", 70);
        int port = server.port;
        server.close();
        start(folder.resolve("data"), port); // it is all still there
        User c = new User("Cleo", "", "", "", new HashMap<>());
        until(() -> c.row("News") != null);
        c.activate.accept(c.row("News").id());
        until(() -> c.read("log, Admin: line 70."));
        assertEquals("log, Admin: line 21.", c.chat.get(0));
        assertFalse(c.read("hello"));
        c.top.accept(news);
        c.top.accept(news); // while it is on its way
        until(() -> c.read("log, Bo: one"));
        assertEquals(List.of("log, Bo: one", "log, Bo: two", "log, Bo: three", "log, Bo: four", "log, Admin: hello", "log, Admin: line 1."), c.chat.subList(0, 6));
        assertEquals(75, c.chat.stream().filter(x -> x.startsWith("log, ")).count());

        // the others were connected all the time and see everything once again
        until(() -> b.room.state() != null && b.read("log, Admin: line 70.") && a.row("News") != null);
        assertEquals(1, b.chat.stream().filter(x -> x.endsWith(" line 70.")).count());

        // cleared for everybody, but only with the right
        int number = Integer.parseInt(news.substring(1));
        c.tell("t", "clear", "channel", number);
        until(() -> c.read("(channel.clear)"));
        a.choose("News", "Clear Log");
        until(() -> c.read("was cleared by") && !c.read("line 70.") && c.read("Nothing was written here yet."));
        a.room.say(news, "a new start");
        until(() -> c.read("in text, Admin: a new start") && b.read("in text, Admin: a new start"));

        // who may enter may read, who may write in the channel may write
        a.tell("t", "groupNode", "group", a.group("Everybody"), "node", "-chat.channel", "on", true, "channel", Integer.parseInt(news.substring(1)));
        until(() -> !may(b, "chat.channel", news) && may(b, "channel.join", news));
        b.room.say(news, "again");
        until(() -> b.read("(chat.channel)"));
        a.tell("t", "groupNode", "group", a.group("Everybody"), "node", "-channel.join", "on", true, "channel", Integer.parseInt(news.substring(1)));
        until(() -> !may(b, "channel.join", news));
        a.room.say(news, "secret");
        until(() -> a.read("in text, Admin: secret"));
        b.tell("t", "history", "channel", Integer.parseInt(news.substring(1)));
        until(() -> b.read("(channel.join)"));
        assertFalse(b.read("secret"));
    }

    @Test
    void aTunnel() throws Exception {
        try (java.net.DatagramSocket free = new java.net.DatagramSocket()) {
            System.setProperty("shadow.tunnel.local", "127.0.0.1:" + free.getLocalPort());
        }
        Tunnels.Opener usual = Tunnels.opener;
        Tunnels.opener = id -> com.github.ozanaaslan.ts3jbridge.direct.Tunnel.local(Tunnels.PROTOCOL, System.getProperty("shadow.tunnel.ticket"));
        try {
            Path data = folder.resolve("data");
            String key = start(data, 0);
            User a = new User("Admin", "", key, "", new HashMap<>());
            User b = new User("Bo", "", "", "", new HashMap<>());
            until(() -> a.row("Bo") != null && b.row("Admin") != null);
            assertFalse(b.offers("", "Start Tunnel"));
            b.tell("t", "tunnel", "on", true);
            until(() -> b.read("server.tunnel")); // only admins
            a.choose("", "Start Tunnel");
            until(() -> a.offers("", "Tunnel"));
            assertTrue(b.room.state().tunnel().isEmpty(), "only admins see the link");
            a.choose("", "Tunnel > Copy Link");
            String link = a.copied;
            assertTrue(link.matches("shadow://[a-z2-7]{52}\\.iroh"), link);

            User c = new User("Far", "", "", "", new HashMap<>(), link);
            until(() -> a.row("Far") != null && c.row("Admin") != null);
            c.room.say(ShadowSession.CHANNEL, "hello from far away");
            until(() -> a.read("Far: hello from far away"));
            Path picture = folder.resolve("some.bin");
            byte[] much = new byte[3_000_000];
            new java.util.Random(1).nextBytes(much);
            Files.write(picture, much);
            c.drop.accept(ShadowSession.CHANNEL, List.of(picture));
            until(() -> a.files.size() == 1);
            Path got = folder.resolve("got.bin");
            a.room.fetch(a.files.get(0), got, p -> { }).get(20, TimeUnit.SECONDS);
            org.junit.jupiter.api.Assertions.assertArrayEquals(much, Files.readAllBytes(got));
            until(() -> "UDP".equals(c.rows.get(0).info("Sound")));
            a.choose("Far", "Client Connection Info");
            until(() -> a.window != null && a.fields().contains("tunnel"));

            int port = server.port; // the link outlives a restart, and people come back
            server.close();
            start(data, port);
            until(() -> a.row("Far") != null && c.row("Admin") != null);
            until(() -> a.offers("", "Tunnel"));
            assertEquals(link, "shadow://" + a.room.state().tunnel());

            System.setProperty("shadow.tunnel.local", "127.0.0.1:0");
            a.choose("", "Tunnel > New Link");
            until(() -> !a.room.state().tunnel().isEmpty() && !link.endsWith(a.room.state().tunnel()));
            until(() -> a.row("Far") == null);
            a.choose("", "Tunnel > Stop Tunnel");
            until(() -> a.offers("", "Start Tunnel"));
        } finally {
            Tunnels.opener = usual;
            System.clearProperty("shadow.tunnel.local");
        }
    }

    @Test
    void linksToServersAndCalls() throws Exception {
        String key = start(folder.resolve("data"), 0);
        User a = new User("Admin", "", key, "", new HashMap<>());
        User b = new User("Bo", "", "", "AAAAAAAAAAAAAAAAAAAAAAAAAAA=", new HashMap<>());
        until(() -> a.row("Bo") != null && b.row("Admin") != null);
        int id = b.room.state().me().id();
        b.room.say(ShadowSession.CHANNEL, "Shadow://CallMe/99 or shadow://callmenot.example.com");
        String made = "shadow://callme/" + id;
        until(() -> a.read("Bo: " + made + " or shadow://callmenot.example.com")); // nobody can name somebody else
        assertTrue(b.read("shadow://callme or"));
        assertTrue(a.click.test(made));
        until(() -> a.pokes.contains("follow " + made + " from ")); // an ID that nobody has checked calls nobody
        a.tell("t", "confirm", "who", id, "on", true);
        until(() -> a.room.state().people().get(id).confirmed());
        a.click.test(made);
        until(() -> a.pokes.contains("follow " + made + " from AAAAAAAAAAAAAAAAAAAAAAAAAAA="));
        assertFalse(a.click.test("https://example.com"));
    }

    @Test
    void addresses() {
        assertEquals("voice.example.com:9797", Address.of("shadow://Voice.Example.com/").toString());
        assertEquals("10.0.0.7:5000", Address.of(" 10.0.0.7:5000").toString());
        assertEquals("example.com", Address.of("example.com:443").toString());
        assertEquals("wss://[::1]:9797/shadow", Address.of("::1").uri().toString());
        String id = "a".repeat(51) + "q.iroh";
        assertEquals(id, Address.of("shadow://" + id.toUpperCase(java.util.Locale.ROOT) + ":9797/").toString());
        assertEquals(32, Address.of(id).tunnel().length);
        for (String bad : List.of("abc.iroh", "", "a b", "me@host", "host:99999", "host:x")) {
            assertThrows(IllegalArgumentException.class, () -> Address.of(bad), bad);
        }
    }

    @Test
    void json() {
        Map<String, Object> m = Json.read(" {\"a\":[1,-2.5e1,true,null,{}],\"b\":\"\\u00e4\\n\\\"\", \"c\":{\"d\":7}} ");
        assertEquals("\u00e4\n\"", Json.text(m, "b"));
        assertEquals(-25.0, Json.list(Map.of("a", List.of(-25.0)), "a").get(0));
        assertEquals(7, Json.number(Json.map(m, "c"), "d"));
        assertEquals("{\"x\":\"a\\\"\\u000a\",\"y\":3,\"z\":true}", Json.write("x", "a\"\n", "y", 3, "z", true));
        for (String bad : List.of("", "{", "[1]", "{\"a\":}", "{\"a\":1}x", "{\"a\":tru}", "[".repeat(100))) {
            assertThrows(IllegalArgumentException.class, () -> Json.read(bad), bad);
        }
    }
}
