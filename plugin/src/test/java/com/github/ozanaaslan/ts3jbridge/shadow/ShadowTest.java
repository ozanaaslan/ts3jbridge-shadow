package com.github.ozanaaslan.ts3jbridge.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.ozanaaslan.ts3jbridge.api.log.Logger;
import com.github.ozanaaslan.ts3jbridge.api.ui.ServerPage;
import com.github.ozanaaslan.ts3jbridge.direct.Line;
import com.github.ozanaaslan.ts3jbridge.direct.Person;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Collections;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Calls between several users in one process, with connections made of queues. */
class ShadowTest {

    private static final Logger LOG = (Logger) Proxy.newProxyInstance(Logger.class.getClassLoader(), new Class<?>[] {Logger.class}, (p, m, a) -> null);
    private static final byte[] END = new byte[0];

    private final Map<Integer, User> users = new ConcurrentHashMap<>();

    /** One end of a connection. */
    private static class Pipe implements Line {
        final BlockingQueue<byte[]> notes = new LinkedBlockingQueue<>();
        final BlockingQueue<byte[]> sound = new LinkedBlockingQueue<>();
        Pipe other;
        volatile boolean closed;

        @Override
        public Person person() {
            return null;
        }

        @Override
        public void write(byte[] message) throws IOException {
            check();
            other.notes.add(message);
        }

        @Override
        public byte[] read() throws IOException {
            return take(notes);
        }

        @Override
        public void send(byte[] small) throws IOException {
            check();
            other.sound.add(small);
        }

        @Override
        public byte[] receive() throws IOException {
            return take(sound);
        }

        private byte[] take(BlockingQueue<byte[]> from) throws IOException {
            try {
                byte[] b = from.take();
                if (b == END) {
                    from.add(END);
                    throw new IOException("closed");
                }
                return b;
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
        }

        private void check() throws IOException {
            if (closed) {
                throw new IOException("closed");
            }
        }

        @Override
        public void close() {
            for (Pipe p : new Pipe[] {this, other}) {
                p.closed = true;
                p.notes.add(END);
                p.sound.add(END);
            }
        }
    }

    private final class User implements Calls.World, Voice.Devices {
        final int id;
        final Map<String, Consumer<Line>> doors = new ConcurrentHashMap<>();
        final List<String> order = new CopyOnWriteArrayList<>();
        volatile boolean teamSpeakMuted;
        volatile boolean blocksAll;
        volatile boolean reachable = true;
        volatile double heard;
        volatile Pipe pipe;
        final List<String> texts = new CopyOnWriteArrayList<>();
        final List<String> happened = new CopyOnWriteArrayList<>();
        volatile boolean meets = true;
        volatile boolean known = true; // on the same TeamSpeak server as the others
        final List<String> read = new CopyOnWriteArrayList<>();
        final Calls calls = new Calls(this, LOG, v -> texts.add(v.text()));

        User(int id) {
            this.id = id;
            users.put(id, this);
        }

        Person person() {
            return new Person(1, id, "uid" + id, "P" + id);
        }

        Calls.State state() {
            return calls.view().state();
        }

        @Override
        public void tell(Person to, String text) {
            users.get(to.id()).calls.received(person(), text);
        }

        @Override
        public boolean blocks(Person who) {
            return blocksAll;
        }

        @Override
        public void expect(String call, Person who, Consumer<Line> handler) {
            doors.put(call + who.uid(), handler);
        }

        @Override
        public void refuse(String call, Person who) {
            doors.remove(call + who.uid());
        }

        @Override
        public void connect(String call, Person who, Consumer<Line> handler) {
            Consumer<Line> there = users.get(who.id()).doors.get(call + person().uid());
            if (there == null || !reachable) {
                return;
            }
            Pipe a = new Pipe();
            Pipe b = new Pipe();
            a.other = b;
            b.other = a;
            pipe = a;
            users.get(who.id()).pipe = b;
            new Thread(() -> handler.accept(a)).start();
            new Thread(() -> there.accept(b)).start();
        }

        @Override
        public void muteTeamSpeak() {
            if (!teamSpeakMuted) {
                order.add("mute");
            }
            teamSpeakMuted = true;
        }

        @Override
        public void restoreTeamSpeak() {
            teamSpeakMuted = false;
        }

        @Override
        public void said(Person who, String text) {
            read.add(text);
        }

        @Override
        public void event(boolean bad, String text) {
            happened.add(text);
        }

        @Override
        public java.util.Optional<Person> find(String uid) {
            return users.values().stream().filter(u -> u.person().uid().equals(uid) && u.known).map(User::person).findFirst();
        }

        @Override
        public void meet(Person by, Person who, Consumer<Boolean> answer) {
            answer.accept(meets);
        }

        @Override
        public Voice voice(Voice.Way way) {
            order.add("voice");
            return new Voice(way, 0, this, LOG);
        }

        @Override
        public Voice.Mic microphone() {
            return new Voice.Mic() {
                int n;

                @Override
                public boolean read(short[] sound) {
                    for (int i = 0; i < sound.length; i++) {
                        sound[i] = (short) (Math.sin(n++ * 2 * Math.PI * 440 / 48000) * 8000);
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

    @AfterEach
    void stop() {
        users.values().forEach(u -> u.calls.close());
    }

    private static void until(BooleanSupplier what) throws InterruptedException {
        for (int i = 0; i < 1000 && !what.getAsBoolean(); i++) {
            Thread.sleep(10);
        }
        assertTrue(what.getAsBoolean());
    }

    private static void talking(User a, User b) throws InterruptedException {
        until(() -> a.state() == Calls.State.TALKING && b.state() == Calls.State.TALKING);
    }

    @Test
    void talksAndHangsUp() throws Exception {
        User a = new User(1);
        User b = new User(2);
        a.calls.call(b.person());
        until(() -> b.state() == Calls.State.RINGING);
        assertEquals(Calls.State.CALLING, a.state());
        assertFalse(b.teamSpeakMuted); // nothing happens before they accept
        b.calls.accept();
        talking(a, b);
        assertTrue(a.teamSpeakMuted && b.teamSpeakMuted);
        assertEquals(List.of("mute", "voice"), a.order); // never the other way round
        until(() -> a.heard > 5000 && b.heard > 5000);
        a.calls.mute(true);
        until(() -> b.calls.view().others().get(0).muted() && b.heard < 10);
        assertTrue(a.heard > 5000);
        a.calls.mute(false);
        until(() -> b.heard > 5000);
        a.calls.say("Hi | <b>\u00e4</b>\nsecond");
        a.calls.say("\uD83D\uDE00".repeat(Calls.LONGEST));
        until(() -> b.read.size() == 2);
        assertEquals("Hi | <b>\u00e4</b>\nsecond", b.read.get(0));
        assertEquals("\uD83D\uDE00".repeat(Calls.LONGEST / 2), b.read.get(1)); // no half signs
        assertTrue(a.read.isEmpty());
        b.calls.end();
        until(() -> a.state() == Calls.State.ENDED && b.state() == Calls.State.ENDED);
        assertEquals("The call was ended.", a.calls.view().text());
        assertFalse(a.teamSpeakMuted || b.teamSpeakMuted);
        until(() -> a.pipe.closed);
        assertTrue(a.doors.isEmpty() && b.doors.isEmpty());
    }

    @Test
    void everyCallHasKeysOfItsOwn() throws Exception {
        List<String> numbers = new ArrayList<>();
        List<byte[]> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        for (int i = 0; i < 2; i++) {
            Pipe one = new Pipe();
            Pipe two = new Pipe() {
                @Override
                public byte[] read() throws IOException {
                    byte[] b = super.read();
                    seen.add(b);
                    return b;
                }
            };
            one.other = two;
            two.other = one;
            var first = java.util.concurrent.CompletableFuture.supplyAsync(() -> begin(one, "call"));
            CallLine b = begin(two, "call");
            CallLine a = first.get();
            assertEquals(a.number(), b.number());
            numbers.add(a.number());
            a.write("secret words".getBytes());
            assertEquals("secret words", new String(b.read()));
            assertFalse(new String(seen.get(seen.size() - 1), java.nio.charset.StandardCharsets.ISO_8859_1).contains("secret"));
            b.send(new byte[] {1, 2, 3});
            assertTrue(java.util.Arrays.equals(new byte[] {1, 2, 3}, a.receive()));

            // somebody in between changes or sends something
            one.sound.add(new byte[40]);
            b.send(new byte[] {4});
            assertTrue(java.util.Arrays.equals(new byte[] {4}, a.receive()));
            byte[] again = seen.get(seen.size() - 1);
            two.notes.add(again);
            org.junit.jupiter.api.Assertions.assertThrows(IOException.class, b::read);
        }
        assertFalse(numbers.get(0).equals(numbers.get(1)));

        // an old version, or the own key sent back
        Pipe one = new Pipe();
        one.other = one;
        org.junit.jupiter.api.Assertions.assertThrows(IOException.class, () -> CallLine.begin(one, "call"));
        Pipe two = new Pipe();
        two.other = new Pipe();
        two.notes.add("here".getBytes());
        org.junit.jupiter.api.Assertions.assertThrows(IOException.class, () -> CallLine.begin(two, "call"));
    }

    private static CallLine begin(Line l, String call) {
        try {
            return CallLine.begin(l, call);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static String with(User u) {
        return u.calls.view().others().stream().map(o -> o.who().name()).sorted().toList().toString();
    }

    @Test
    void severalInOneCall() throws Exception {
        User a = new User(1);
        User b = new User(2);
        User c = new User(3);
        User d = new User(4);
        a.calls.call(b.person());
        until(() -> b.state() == Calls.State.RINGING);
        b.calls.accept();
        talking(a, b);
        b.calls.mute(true);
        a.calls.call(c.person());
        until(() -> c.state() == Calls.State.RINGING);
        assertEquals(2, c.calls.size());
        c.calls.accept();
        until(() -> with(a).equals("[P2, P3]") && with(b).equals("[P1, P3]") && with(c).equals("[P1, P2]"));
        until(() -> c.calls.view().others().stream().filter(o -> o.muted()).map(o -> o.who().name()).toList().equals(List.of("P2"))); // who was muted before
        until(() -> a.heard > 4000 && b.heard > 4000 && c.heard > 4000);
        c.calls.say("hello both");
        until(() -> a.read.contains("hello both") && b.read.contains("hello both"));

        c.calls.call(d.person()); // anybody can add somebody
        until(() -> d.state() == Calls.State.RINGING);
        d.calls.end();
        until(() -> c.happened.contains("\"P4\" declined."));
        User e = new User(5);
        c.calls.call(e.person());
        until(() -> e.state() == Calls.State.RINGING);
        e.calls.accept();
        until(() -> with(e).equals("[P1, P2, P3]") && with(a).equals("[P2, P3, P5]") && with(b).equals("[P1, P3, P5]"));

        a.calls.end(); // who began it leaves, the others go on
        until(() -> with(b).equals("[P3, P5]") && with(c).equals("[P2, P5]") && with(e).equals("[P2, P3]"));
        assertTrue(b.happened.contains("\"P1\" left the call"));
        assertFalse(a.teamSpeakMuted);
        assertTrue(b.teamSpeakMuted);

        User f = new User(6);
        b.meets = false; // does not want to be connected with the next one, and leaves
        c.calls.call(f.person());
        until(() -> f.state() == Calls.State.RINGING);
        f.calls.accept();
        until(() -> b.state() == Calls.State.ENDED && with(f).equals("[P3, P5]") && with(c).equals("[P5, P6]"));
        assertFalse(b.teamSpeakMuted);
        User g = new User(7);
        g.known = false;
        c.calls.call(g.person());
        until(() -> g.state() == Calls.State.RINGING);
        g.calls.accept();
        until(() -> c.happened.stream().anyMatch(x -> x.contains("does not hear everybody")));
        assertEquals("[P3]", with(g));
        for (User u : List.of(c, e, f)) {
            u.calls.end();
        }
        until(() -> users.values().stream().noneMatch(u -> u.teamSpeakMuted || u.state() == Calls.State.TALKING));
        assertEquals("The call was ended.", g.calls.view().text());
        assertTrue(users.values().stream().allMatch(u -> u.doors.isEmpty()));
    }

    private static com.github.ozanaaslan.ts3jbridge.direct.Circle circle(User u, String kind, List<String> got) {
        return u.calls.circle(kind).orElseThrow().onJoin(p -> got.add("+" + p.name())).onData((p, m) -> got.add(p.name() + ":" + m.length));
    }

    @Test
    void modulesReachEachOtherInACall() throws Exception {
        User a = new User(1);
        User b = new User(2);
        User c = new User(3);
        List<String> atA = new CopyOnWriteArrayList<>();
        List<String> atB = new CopyOnWriteArrayList<>();
        List<String> atC = new CopyOnWriteArrayList<>();
        assertTrue(a.calls.circle("video").isEmpty());
        a.calls.call(b.person());
        until(() -> b.state() == Calls.State.RINGING);
        b.calls.accept();
        talking(a, b);
        var va = circle(a, "video", atA);
        var other = a.calls.circle("other").orElseThrow().onJoin(p -> atA.add("wrong")).onData((p, m) -> atA.add("wrong"));
        assertTrue(va.server() < 0 && !va.once());
        assertTrue(va.people().isEmpty()); // the other one has not begun it
        var vb = circle(b, "video", atB);
        until(() -> atA.equals(List.of("+P2")) && atB.equals(List.of("+P1")));
        assertEquals(Ties.id("uid2"), va.people().get(0).id()); // the same number wherever they are known from
        for (int i = 0; i < 40; i++) {
            va.send(new byte[1_000_000]);
        }
        a.calls.say("in between");
        until(() -> b.read.contains("in between"));
        until(() -> atB.size() == 41);
        assertEquals("P1:1000000", atB.get(40));
        until(() -> va.waiting(va.people().get(0)) == 0);

        a.calls.call(c.person()); // comes later
        until(() -> c.state() == Calls.State.RINGING);
        c.calls.accept();
        until(() -> with(c).equals("[P1, P2]"));
        var vc = circle(c, "video", atC);
        until(() -> atC.size() == 2 && va.people().size() == 2 && vb.people().size() == 2);
        vc.send(vc.people().get(0), new byte[7]);
        until(() -> atA.contains("P3:7") != atB.contains("P3:7"));

        vb.close();
        until(() -> va.people().size() == 1 && vc.people().size() == 1);
        assertTrue(vb.people().isEmpty());
        var again = circle(b, "video", atB);
        until(() -> again.people().size() == 2 && va.people().size() == 2);
        assertFalse(atA.contains("wrong"));
        assertTrue(other.people().isEmpty());

        c.calls.end();
        until(() -> va.people().size() == 1 && again.people().size() == 1);
        a.calls.end();
        until(() -> va.people().isEmpty() && again.people().isEmpty() && b.calls.circle("video").isEmpty());
    }

    @Test
    void declinedBusyAndBlocked() throws Exception {
        User a = new User(1);
        User b = new User(2);
        User c = new User(3);
        a.calls.call(b.person());
        until(() -> b.state() == Calls.State.RINGING);
        c.calls.call(b.person());
        until(() -> c.calls.view().text().startsWith("Busy"));
        b.calls.end();
        until(() -> a.calls.view().text().equals("Declined."));
        assertEquals(Calls.State.NONE, b.state());
        a.calls.call(b.person()); // at once again: they are not rung
        until(() -> Collections.frequency(a.texts, "Declined.") == 2);
        assertEquals(Calls.State.NONE, b.state());
        b.blocksAll = true;
        c.calls.call(b.person());
        Thread.sleep(200);
        assertEquals(Calls.State.NONE, b.state());
        assertEquals(Calls.State.CALLING, c.state()); // learns nothing
        c.calls.end();
        assertFalse(a.teamSpeakMuted || b.teamSpeakMuted || c.teamSpeakMuted);
    }

    @Test
    void bothCallAtOnce() throws Exception {
        User a = new User(1);
        User b = new User(2);
        a.calls.call(b.person());
        b.calls.call(a.person());
        until(() -> a.state() != Calls.State.NONE && b.state() != Calls.State.NONE);
        Thread.sleep(100);
        a.calls.accept(); // only counts if one of them was a little later
        b.calls.accept();
        talking(a, b);
    }

    @Test
    void lostConnectionGivesTheMicrophoneBack() throws Exception {
        User a = new User(1);
        User b = new User(2);
        a.calls.call(b.person());
        until(() -> b.state() == Calls.State.RINGING);
        b.calls.accept();
        talking(a, b);
        a.pipe.close();
        until(() -> a.state() == Calls.State.ENDED && b.state() == Calls.State.ENDED);
        assertEquals("The connection was lost.", a.calls.view().text());
        assertFalse(a.teamSpeakMuted || b.teamSpeakMuted);
    }

    @Test
    void strangersCannotEndOrJoin() throws Exception {
        User a = new User(1);
        User b = new User(2);
        User c = new User(3);
        a.calls.call(b.person());
        until(() -> b.state() == Calls.State.RINGING);
        String id = a.doors.keySet().iterator().next().substring(0, 16);
        c.tell(b.person(), "end|" + id);
        c.tell(a.person(), "yes|" + id);
        c.tell(a.person(), "rubbish");
        c.tell(a.person(), "call|../../x|1");
        Thread.sleep(100);
        assertEquals(Calls.State.RINGING, b.state());
        assertEquals(Calls.State.CALLING, a.state());
    }

    @Test
    void theCodeKeepsTheSound() {
        Adpcm code = new Adpcm();
        double noise = 0;
        double signal = 0;
        for (int f = 0; f < 50; f++) {
            short[] in = new short[Adpcm.FRAME];
            for (int i = 0; i < in.length; i++) {
                double t = (f * Adpcm.FRAME + i) / 48000.0;
                in[i] = (short) (6000 * Math.sin(2 * Math.PI * 220 * t) + 2500 * Math.sin(2 * Math.PI * 1900 * t) + 800 * Math.sin(2 * Math.PI * 5200 * t));
            }
            byte[] packet = code.encode(f, in);
            assertTrue(Adpcm.valid(packet));
            assertEquals(f, Adpcm.number(packet));
            short[] out = Adpcm.decode(packet);
            for (int i = 0; i < in.length && f > 0; i++) {
                signal += (double) in[i] * in[i];
                noise += Math.pow(in[i] - out[i], 2);
            }
        }
        double decibels = 10 * Math.log10(signal / noise);
        assertTrue(decibels > 25, "only " + decibels + " dB");
        assertFalse(Adpcm.valid(new byte[3]));
    }

    /** Opus moves the phase, so what counts is how loud each tone comes out. */
    private static double loudness(short[] sound, int from, double hertz) {
        double a = 0;
        double b = 0;
        for (int i = from; i < sound.length; i++) {
            a += sound[i] * Math.cos(2 * Math.PI * hertz * i / 48000);
            b += sound[i] * Math.sin(2 * Math.PI * hertz * i / 48000);
        }
        return 2 * Math.hypot(a, b) / (sound.length - from);
    }

    @Test
    void opusKeepsTheSoundAndCoversWhatIsLost() {
        Opus code = new Opus();
        Opus.Reader reader = new Opus.Reader();
        short[] all = new short[50 * Adpcm.FRAME];
        long start = System.nanoTime();
        for (int f = 0; f < 50; f++) {
            short[] in = new short[Adpcm.FRAME];
            for (int i = 0; i < in.length; i++) {
                double t = (f * Adpcm.FRAME + i) / 48000.0;
                in[i] = (short) (6000 * Math.sin(2 * Math.PI * 220 * t) + 2500 * Math.sin(2 * Math.PI * 1900 * t) + 800 * Math.sin(2 * Math.PI * 9000 * t));
            }
            byte[] packet = code.encode(f, in);
            assertTrue(Opus.valid(packet));
            assertFalse(Adpcm.valid(packet));
            assertEquals(165, packet.length); // all the same
            assertEquals(f, Adpcm.number(packet));
            short[] out = f == 30 ? reader.missing() : reader.read(packet);
            System.arraycopy(out, 0, all, f * Adpcm.FRAME, out.length);
        }
        long each = (System.nanoTime() - start) / 50_000;
        assertTrue(each < 10_000, "takes " + each + " microseconds of 20000");
        assertEquals(6000, loudness(all, 9600, 220), 500);
        assertEquals(2500, loudness(all, 9600, 1900), 250);
        assertEquals(800, loudness(all, 9600, 9000), 120);
        double lost = 0;
        for (int i = 30 * Adpcm.FRAME; i < 31 * Adpcm.FRAME; i++) {
            lost = Math.max(lost, Math.abs(all[i]));
        }
        assertTrue(lost > 3000, "a gap with " + lost);
        // the other way, nonsense, and back again
        assertEquals(Adpcm.FRAME, reader.read(new Adpcm().encode(1, new short[Adpcm.FRAME])).length);
        assertNull(reader.missing());
        byte[] odd = new byte[200];
        java.util.Arrays.fill(odd, (byte) 0xff);
        odd[0] = 2;
        reader.read(odd);
        reader.read(new byte[] {2, 0, 0, 0, 1, 3});
        assertEquals(Adpcm.FRAME, reader.read(code.encode(51, new short[Adpcm.FRAME])).length);
    }

    @Test
    void unevenPacketsComeOutEvenly() {
        Jitter j = new Jitter(new Jitter.Reader() {
            @Override
            public short[] read(byte[] packet) {
                short[] s = new short[Adpcm.FRAME];
                s[0] = packet[0];
                return s;
            }

            @Override
            public short[] missing() {
                return null;
            }
        });
        List<Integer> out = new ArrayList<>();
        int[] arrive = {1, 3, 2, 4, 6, 7, 5, 9, 8, 10, 12, 13, 14, 15, 16, 17}; // 11 is lost
        for (int i = 0; i < 24; i++) {
            if (i < arrive.length) {
                j.put(arrive[i], new byte[] {(byte) arrive[i]});
            }
            out.add((int) j.next()[0]);
        }
        out.removeIf(v -> v == 0);
        assertEquals(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 12, 13, 14, 15, 16, 17), out);
        for (int i = 0; i < 1000; i++) { // somebody sends far too much
            j.put(100 + i, new byte[1]);
        }
        assertTrue(j.held() <= 30);
    }

    @Test
    @SuppressWarnings("unchecked")
    void looksLikeAServerWithOneChannel() {
        List<String> chat = new ArrayList<>();
        List<List<ServerPage.Row>> trees = new ArrayList<>();
        List<String> done = new ArrayList<>();
        ServerPage page = (ServerPage) Proxy.newProxyInstance(ServerPage.class.getClassLoader(), new Class<?>[] {ServerPage.class}, (p, m, a) -> {
            switch (m.getName()) {
                case "setRows" -> trees.add(List.copyOf((List<ServerPage.Row>) a[0]));
                case "event" -> chat.add((String) a[1]);
                case "message" -> chat.add(a[0] + ": " + a[2]);
                default -> { }
            }
            return p;
        });
        CallView view = new CallView(page, "Nova", (CallView.Actions) Proxy.newProxyInstance(CallView.class.getClassLoader(),
                new Class<?>[] {CallView.Actions.class}, (p, m, a) -> {
                    if (m.getReturnType() == List.class) {
                        return List.of();
                    }
                    done.add(m.getName() + (a == null ? "" : " " + a[a.length - 1]));
                    return null;
                }));
        Person ben = new Person(1, 2, "uid2", "Ben\n");
        view.show(new Calls.View(Calls.State.CALLING, ben, "", 0, false, List.of(), null));
        assertEquals(1, trees.get(trees.size() - 1).size());
        view.show(new Calls.View(Calls.State.TALKING, ben, "", 0, true, List.of(new Calls.Other(4, ben, false, "12345")), null));
        assertEquals(List.of("Shadow: Ben", "Private call", "Ben", "Nova"), trees.get(trees.size() - 1).stream().map(ServerPage.Row::text).toList());
        assertEquals(ServerPage.Icon.MICROPHONE_MUTED, trees.get(trees.size() - 1).get(3).icon());
        view.menu("p4").get(0).more().get(5).action().run();
        view.menu("").get(1).action().run();
        view.menu("").get(2).action().run();
        assertEquals(List.of("volume 1.5", "deafen true", "end"), done);
        view.said("Ben\n", "hello");
        view.show(new Calls.View(Calls.State.ENDED, ben, "The call was ended.", 0, false, List.of(), null));
        assertTrue(trees.get(trees.size() - 1).isEmpty());
        assertTrue(chat.containsAll(List.of("Ben: hello", "The call was ended.")), chat.toString());
    }

    @Test
    void findsTheDeviceOfTeamSpeak() {
        assertTrue(JavaDevices.same("Microphone (USB Audio Device)", "Microphone (USB Audio Device)"));
        assertTrue(JavaDevices.same("Microphone (Some Long Name Of A Device)", "Microphone (Some Long Name Of A"));
        assertFalse(JavaDevices.same("Microphone", "Microphone (Webcam)"));
        assertFalse(JavaDevices.same("", "Primary Sound Capture Driver"));
    }
}
