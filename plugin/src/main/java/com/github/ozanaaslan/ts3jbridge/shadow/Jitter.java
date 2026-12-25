package com.github.ozanaaslan.ts3jbridge.shadow;

import java.util.TreeMap;

/**
 * Packets arrive unevenly, in the wrong order or never; sound has to come out evenly. Holds back a little sound, more
 * when the connection is uneven, and fills gaps.
 */
final class Jitter {

    /** Makes sound of packets, in their order. */
    interface Reader {
        /** @return null if it is none */
        short[] read(byte[] packet);

        /** What was probably in a lost one, null for no idea. */
        short[] missing();
    }

    private static final int GUESSED = 5; // lost packets in a row, then it is silent
    private static final int LEAST = 3; // packets of 20 ms
    private static final int MOST = 10;
    private static final int FAR = 500; // numbers further away belong to a new start

    private final TreeMap<Integer, byte[]> waiting = new TreeMap<>();
    private final Reader reader;
    private int next;
    private int target = LEAST;
    private boolean filling = true;
    private int empty = FAR; // packets without sound in a row
    private int good;
    private int tooMany;
    private short[] last;

    Jitter(Reader reader) {
        this.reader = reader;
    }

    synchronized void put(int number, byte[] packet) {
        if (!filling && Math.abs((long) number - next) > FAR) {
            waiting.clear();
            filling = true;
        } else if (!filling && number < next) {
            return; // too late
        }
        waiting.put(number, packet);
        if (waiting.size() > MOST * 3) {
            waiting.pollFirstEntry();
            next = Math.max(next, waiting.firstKey());
        }
    }

    /** The next 20 ms. Called evenly. */
    synchronized short[] next() {
        if (filling) {
            if (waiting.size() < target) {
                return gap();
            }
            filling = false;
            if (empty < 15) { // it ran dry in the middle, not after a pause
                target = Math.min(MOST, target + 1);
            }
            next = waiting.firstKey();
        }
        tooMany = waiting.size() > target + 3 ? tooMany + 1 : 0;
        if (tooMany > 25) { // the other clock is faster, or a wave of late packets came: catch up
            waiting.remove(next++);
            tooMany = 0;
        }
        byte[] packet = waiting.remove(next);
        if (packet == null && waiting.isEmpty()) {
            filling = true;
            return gap();
        }
        next++;
        short[] sound = packet == null ? null : reader.read(packet);
        if (sound == null) {
            return gap();
        }
        empty = 0;
        if (++good > 3000) { // a minute without trouble
            target = Math.max(LEAST, target - 1);
            good = 0;
        }
        last = sound;
        return sound;
    }

    /** A missing piece is guessed, or covered with the last one, fading out; then it is silent. */
    private short[] gap() {
        good = 0;
        if (empty < GUESSED && last != null) {
            short[] guess = reader.missing();
            if (guess != null) {
                empty++;
                return guess;
            }
        }
        short[] out = new short[Adpcm.FRAME];
        if (empty++ == 0 && last != null) {
            for (int i = 0; i < out.length; i++) {
                out[i] = (short) (last[out.length - 1 - i] * (out.length - i) / out.length); // backwards: no jump at the start
            }
        }
        return out;
    }

    synchronized int held() {
        return waiting.size();
    }
}
