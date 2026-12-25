package com.github.ozanaaslan.ts3jbridge.shadow;

import java.nio.ByteBuffer;

/**
 * Speech in a quarter of its size: IMA ADPCM, 48 kHz mono, about 200 kbit/s. Every packet can be read alone, so a lost
 * one is not heard in those after it. For sounds that are kept, and for servers that choose it instead of {@link Opus}.
 */
final class Adpcm {

    /** Samples in a packet: 20 ms. */
    static final int FRAME = 960;
    /** Bytes of a packet: kind, number, first value, step, two samples in each byte. */
    static final int BYTES = 1 + 4 + 2 + 1 + FRAME / 2;
    private static final byte KIND = 1;

    private static final int[] MOVE = {-1, -1, -1, -1, 2, 4, 6, 8};
    private static final int[] STEP = new int[89];

    static {
        double s = 7;
        for (int i = 0; i < STEP.length; i++) { // the usual table, within rounding; both sides use this one
            STEP[i] = (int) Math.min(32767, Math.round(s));
            s *= 1.1;
        }
    }

    private int value;
    private int step;

    byte[] encode(int number, short[] samples) {
        ByteBuffer out = ByteBuffer.allocate(BYTES).put(KIND).putInt(number).putShort((short) value).put((byte) step);
        for (int i = 0; i < FRAME; i += 2) {
            out.put((byte) (code(samples[i]) << 4 | code(samples[i + 1])));
        }
        return out.array();
    }

    private int code(short sample) {
        int size = STEP[step];
        int diff = sample - value;
        int code = Math.min(7, Math.abs(diff) * 4 / size) | (diff < 0 ? 8 : 0);
        move(code);
        return code;
    }

    private short move(int code) {
        int size = STEP[step];
        int diff = size * (2 * (code & 7) + 1) / 8;
        value = Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, (code & 8) != 0 ? value - diff : value + diff));
        step = Math.max(0, Math.min(STEP.length - 1, step + MOVE[code & 7]));
        return (short) value;
    }

    /** A whole sound; the last packet is filled with silence. */
    static byte[] encode(short[] sound) {
        Adpcm a = new Adpcm();
        int count = (sound.length + FRAME - 1) / FRAME;
        ByteBuffer out = ByteBuffer.allocate(count * BYTES);
        for (int i = 0; i < count; i++) {
            out.put(a.encode(i, java.util.Arrays.copyOfRange(sound, i * FRAME, (i + 1) * FRAME)));
        }
        return out.array();
    }

    /** What {@link #encode(short[])} made. */
    static short[] decodeAll(byte[] packets) {
        short[] out = new short[packets.length / BYTES * FRAME];
        for (int i = 0; i < packets.length / BYTES; i++) {
            byte[] one = java.util.Arrays.copyOfRange(packets, i * BYTES, (i + 1) * BYTES);
            if (valid(one)) {
                System.arraycopy(decode(one), 0, out, i * FRAME, FRAME);
            }
        }
        return out;
    }

    static boolean valid(byte[] packet) {
        return packet.length == BYTES && packet[0] == KIND && packet[7] >= 0 && packet[7] < STEP.length;
    }

    /** Those of {@link Opus} have it at the same place. */
    static int number(byte[] packet) {
        return ByteBuffer.wrap(packet).getInt(1);
    }

    static short[] decode(byte[] packet) {
        Adpcm a = new Adpcm();
        a.value = ByteBuffer.wrap(packet).getShort(5);
        a.step = packet[7];
        short[] out = new short[FRAME];
        for (int i = 0; i < FRAME; i += 2) {
            int two = packet[8 + i / 2];
            out[i] = a.move(two >> 4 & 15);
            out[i + 1] = a.move(two & 15);
        }
        return out;
    }
}
