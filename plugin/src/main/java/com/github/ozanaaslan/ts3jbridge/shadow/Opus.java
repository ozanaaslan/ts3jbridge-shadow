package com.github.ozanaaslan.ts3jbridge.shadow;

import io.github.jaredmdobson.concentus.OpusApplication;
import io.github.jaredmdobson.concentus.OpusDecoder;
import io.github.jaredmdobson.concentus.OpusEncoder;
import io.github.jaredmdobson.concentus.OpusException;
import java.nio.ByteBuffer;

/**
 * Speech and music with Opus: 48 kHz mono, 64 kbit/s, a third of what {@link Adpcm} needs, and a lost packet is hardly
 * heard. All packets are equally long, so that their length tells nothing about what is said when they are encrypted.
 */
final class Opus {

    private static final byte KIND = 2;
    private static final int BITS = 64_000;
    private static final int HEAD = 1 + 4;
    private static final int LONGEST = 1000;

    private final OpusEncoder encoder;
    private final byte[] room = new byte[LONGEST];

    Opus() {
        try {
            encoder = new OpusEncoder(48_000, 1, OpusApplication.OPUS_APPLICATION_AUDIO);
            encoder.setBitrate(BITS);
            encoder.setUseVBR(false);
            encoder.setComplexity(5);
        } catch (OpusException e) {
            throw new IllegalStateException(e);
        }
    }

    byte[] encode(int number, short[] samples) {
        try {
            int length = encoder.encode(samples, 0, Adpcm.FRAME, room, 0, room.length);
            return ByteBuffer.allocate(HEAD + length).put(KIND).putInt(number).put(room, 0, length).array();
        } catch (OpusException e) {
            throw new IllegalStateException(e);
        }
    }

    static boolean valid(byte[] packet) {
        return packet.length > HEAD && packet.length <= LONGEST && packet[0] == KIND;
    }

    /** What arrives from one person, whichever way they send it. */
    static final class Reader implements Jitter.Reader {
        private OpusDecoder decoder; // null: the last packet was another kind

        @Override
        public short[] read(byte[] packet) {
            if (!valid(packet)) {
                decoder = null;
                return Adpcm.valid(packet) ? Adpcm.decode(packet) : null;
            }
            return decode(packet);
        }

        @Override
        public short[] missing() {
            return decoder == null ? null : decode(null);
        }

        private short[] decode(byte[] packet) {
            short[] out = new short[Adpcm.FRAME];
            try {
                if (decoder == null) {
                    decoder = new OpusDecoder(48_000, 1);
                }
                int got = packet == null ? decoder.decode(null, 0, 0, out, 0, out.length, false) : decoder.decode(packet, HEAD, packet.length - HEAD, out, 0, out.length, false);
                return got == out.length ? out : null;
            } catch (OpusException | RuntimeException e) { // not from a client like this one
                decoder = null;
                return null;
            }
        }
    }
}
