package com.github.ozanaaslan.ts3jbridge.shadow;

import com.github.ozanaaslan.ts3jbridge.api.log.Logger;
import com.github.ozanaaslan.ts3jbridge.direct.Line;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/** The sound of a call or a channel: microphone to the others, and theirs mixed to the speakers. */
final class Voice implements AutoCloseable {

    /** How packets travel. */
    interface Way {
        void send(byte[] packet) throws IOException;

        /** Waits for the next one. */
        Packet receive() throws IOException;
    }

    /** @param from number of who speaks */
    record Packet(int from, byte[] data) {}

    /** The microphone and the speakers. Open blocks a moment. */
    interface Devices {
        Mic microphone() throws IOException;

        Speaker speaker() throws IOException;
    }

    interface Mic extends AutoCloseable {
        /** Waits for 20 ms of sound; false if the device is gone. */
        boolean read(short[] sound);

        @Override
        void close();
    }

    interface Speaker extends AutoCloseable {
        /** Waits until there is room; false if the device is gone. */
        boolean write(short[] sound);

        @Override
        void close();
    }

    /** Louder is speech. */
    static final double SPEAKS = 0.012;
    private static final int AFTER = 25; // packets that are still sent after the last loud one
    private static final int BEFORE = 3; // and before the first, so that no word loses its start

    /** A longer sound, such as one of a soundboard. */
    private final class Track implements ShadowSession.Playing {
        private final short[] sound;
        private final double volume;
        private int at;
        private volatile double level;
        private volatile boolean over;

        Track(short[] sound, double volume) {
            this.sound = sound;
            this.volume = volume;
        }

        private void add(int[] sum, double all) {
            double loud = 0;
            for (int i = 0; i < sum.length && at < sound.length && !over; i++) {
                double v = sound[at++] * volume * all;
                sum[i] += (int) v;
                loud += v * v;
            }
            over |= at >= sound.length;
            level = over ? 0 : Math.sqrt(loud / sum.length) / 32768;
        }

        @Override
        public void stop() {
            over = true;
        }

        @Override
        public boolean isPlaying() {
            return !over && open;
        }
    }

    /** Somebody else. */
    private static final class Source {
        final Jitter jitter = new Jitter(new Opus.Reader());
        volatile double level;
        volatile double volume = 1;
    }

    private final Way way;
    private final Devices devices;
    private final Logger log;
    private final Map<Integer, Source> sources = new ConcurrentHashMap<>();
    private final Queue<short[]> noises = new ConcurrentLinkedQueue<>();
    private final Map<Track, Integer> heard = new ConcurrentHashMap<>(); // and who plays it
    private final Queue<Track> said = new ConcurrentLinkedQueue<>();
    private short[] noise; // plays now
    private int played;
    private volatile double needed; // loudness from which something is sent, 0: always
    private volatile boolean open = true;
    private volatile boolean muted;
    private volatile boolean opus = true;
    private volatile double volume = 1;
    private volatile double mine;
    private volatile boolean hasMic = true;
    private volatile boolean hasSpeaker = true;

    /** With one other person, who has the number 0. */
    Voice(Line line, Devices devices, Logger log) {
        this(new Way() {
            @Override
            public void send(byte[] packet) throws IOException {
                line.send(packet);
            }

            @Override
            public Packet receive() throws IOException {
                return new Packet(0, line.receive());
            }
        }, 0, devices, log);
    }

    Voice(Way way, double needed, Devices devices, Logger log) {
        this.way = way;
        this.needed = needed;
        this.devices = devices;
        this.log = log;
        thread("shadow-microphone", this::speak);
        thread("shadow-receive", this::receive);
        thread("shadow-speaker", this::play);
    }

    private static void thread(String name, Runnable what) {
        Thread t = new Thread(what, name);
        t.setDaemon(true);
        t.setPriority(Thread.MAX_PRIORITY);
        t.start();
    }

    private void speak() {
        Adpcm simple = new Adpcm();
        Opus good = new Opus();
        short[] sound = new short[Adpcm.FRAME];
        int number = 0;
        boolean told = false;
        while (open) {
            try (Mic mic = devices.microphone()) {
                hasMic = true;
                int hold = 0;
                Deque<byte[]> held = new ArrayDeque<>();
                while (open && mic.read(sound)) {
                    boolean silent = muted;
                    double level = silent ? 0 : level(sound);
                    boolean more = !said.isEmpty();
                    if (more) {
                        int[] sum = new int[sound.length];
                        for (int i = 0; i < sum.length; i++) {
                            sum[i] = sound[i];
                        }
                        said.forEach(t -> t.add(sum, 1));
                        said.removeIf(t -> t.over);
                        cut(sum, sound);
                    }
                    hold = silent ? 0 : more || level >= needed ? AFTER : hold - 1;
                    mine = needed > 0 && hold <= 0 ? 0 : level;
                    byte[] packet = opus ? good.encode(++number, sound) : simple.encode(++number, sound);
                    if (silent || !open) {
                        held.clear();
                        continue;
                    }
                    held.add(packet);
                    if (hold <= 0 && needed > 0) {
                        if (held.size() > BEFORE) {
                            held.remove();
                        }
                        continue;
                    }
                    try {
                        while (!held.isEmpty()) {
                            way.send(held.remove());
                        }
                    } catch (IOException e) {
                        if (open && !told) {
                            told = true;
                            log.warn("Sound cannot be sent: {}", e.getMessage());
                        }
                    }
                }
            } catch (IOException | RuntimeException e) {
                missing("microphone", hasMic, e);
            }
            mine = 0;
            hasMic = false;
            said.forEach(Track::stop);
            said.clear();
            rest();
        }
    }

    private void receive() {
        try {
            while (open) {
                Packet p = way.receive();
                if (Opus.valid(p.data()) || Adpcm.valid(p.data())) {
                    source(p.from()).jitter.put(Adpcm.number(p.data()), p.data());
                }
            }
        } catch (IOException e) {
            // the call notices the end itself
        }
    }

    private void play() {
        while (open) {
            try (Speaker speaker = devices.speaker()) {
                hasSpeaker = true;
                boolean there = true;
                while (open && there) {
                    there = speaker.write(mixed());
                }
            } catch (IOException | RuntimeException e) {
                missing("speaker", hasSpeaker, e);
            }
            sources.values().forEach(s -> s.level = 0);
            hasSpeaker = false;
            rest();
        }
    }

    /** The next 20 ms of all others together. */
    private short[] mixed() {
        int[] sum = new int[Adpcm.FRAME];
        for (Source s : sources.values()) {
            short[] one = s.jitter.next();
            s.level = level(one);
            double v = volume * s.volume;
            for (int i = 0; i < sum.length; i++) {
                sum[i] += (int) (one[i] * v);
            }
        }
        noise = noise == null ? noises.poll() : noise;
        if (noise != null) {
            for (int i = 0; i < sum.length && played < noise.length; i++) {
                sum[i] += noise[played++];
            }
            if (played >= noise.length) {
                noise = null;
                played = 0;
            }
        }
        heard.keySet().forEach(t -> t.add(sum, volume));
        heard.keySet().removeIf(t -> t.over);
        short[] out = new short[sum.length];
        cut(sum, out);
        return out;
    }

    private static void cut(int[] sum, short[] to) {
        for (int i = 0; i < to.length; i++) {
            to[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, sum[i]));
        }
    }

    /** For the user alone, together with everything else. @param from who looks as if they talk meanwhile, or -1 */
    ShadowSession.Playing hear(short[] sound, int from, double volume) {
        Track t = new Track(sound, volume);
        heard.put(t, from);
        return t;
    }

    /** For the others, through the microphone, though not while it is muted. */
    ShadowSession.Playing say(short[] sound, double volume) {
        Track t = new Track(sound, volume);
        if (hasMic) {
            said.add(t);
        } else {
            t.stop();
        }
        return t;
    }

    /** A short sound for the user alone, one after the other. 48 kHz mono. */
    void play(short[] sound) {
        if (sound.length > 0 && noises.size() < 4) {
            noises.add(sound);
        }
    }

    private Source source(int from) {
        return sources.computeIfAbsent(from, k -> new Source());
    }

    private void missing(String what, boolean had, Exception e) {
        if (had && open) {
            log.warn("No {}: {}", what, e.toString());
        }
    }

    private void rest() {
        for (int i = 0; i < 20 && open; i++) { // then try again: it may have been plugged in
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static double level(short[] sound) {
        double sum = 0;
        for (short s : sound) {
            sum += (double) s * s;
        }
        return Math.sqrt(sum / sound.length) / 32768;
    }

    /** How it is sent from now on. Both ways are always understood. */
    void opus(boolean value) {
        opus = value;
    }

    void mute(boolean value) {
        muted = value;
    }

    /** Of everybody, 1 is as it was sent. */
    void volume(double value) {
        volume = value;
    }

    /** Loudness now, 0 to 1. */
    double mine() {
        return mine;
    }

    double theirs() {
        return level(0);
    }

    double level(int from) {
        Source s = sources.get(from);
        double level = s == null ? 0 : s.level;
        for (var t : heard.entrySet()) {
            level = t.getValue() == from ? Math.max(level, t.getKey().level) : level;
        }
        return level;
    }

    void volume(int from, double value) {
        source(from).volume = value;
    }

    /** They have left. */
    void forget(int from) {
        sources.remove(from);
    }

    /** From which loudness something is sent, 0: always. */
    void needed(double level) {
        needed = level;
    }

    boolean hasMicrophone() {
        return hasMic;
    }

    boolean hasSpeaker() {
        return hasSpeaker;
    }

    @Override
    public void close() {
        open = false;
    }
}
