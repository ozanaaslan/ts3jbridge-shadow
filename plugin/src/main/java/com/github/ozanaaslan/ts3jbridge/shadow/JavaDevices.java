package com.github.ozanaaslan.ts3jbridge.shadow;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;
import java.util.function.Supplier;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.Mixer;
import javax.sound.sampled.SourceDataLine;
import javax.sound.sampled.TargetDataLine;

/** Microphone and speakers through Java, the ones TeamSpeak uses if Java knows them by that name. */
final class JavaDevices implements Voice.Devices {

    private static final float RATE = 48_000;

    private final Supplier<String> microphone;
    private final Supplier<String> speaker;

    /** @param microphone name of the device, empty for the usual one of the system */
    JavaDevices(Supplier<String> microphone, Supplier<String> speaker) {
        this.microphone = microphone;
        this.speaker = speaker;
    }

    /** Whether both mean the same device. Systems cut long names and add things in front. */
    static boolean same(String teamSpeak, String java) {
        String a = teamSpeak.strip().toLowerCase(Locale.ROOT);
        String b = java.strip().toLowerCase(Locale.ROOT);
        return !a.isEmpty() && !b.isEmpty() && (a.equals(b) || a.length() >= 20 && b.startsWith(a) || b.length() >= 20 && a.startsWith(b));
    }

    private static AudioFormat format(int channels) {
        return new AudioFormat(RATE, 16, channels, true, false);
    }

    /** The named device, otherwise the usual one; mono, or stereo where the device has nothing else. */
    private static <L extends DataLine> L open(Class<L> kind, String name) throws IOException {
        for (int channels = 1; channels <= 2; channels++) {
            DataLine.Info wanted = new DataLine.Info(kind, format(channels));
            for (Mixer.Info m : AudioSystem.getMixerInfo()) {
                if (same(name, m.getName()) && AudioSystem.getMixer(m).isLineSupported(wanted)) {
                    try {
                        return start(kind.cast(AudioSystem.getMixer(m).getLine(wanted)), channels);
                    } catch (LineUnavailableException | IllegalArgumentException e) {
                        // then the usual one
                    }
                }
            }
        }
        Exception why = null;
        for (int channels = 1; channels <= 2; channels++) {
            try {
                return start(kind.cast(AudioSystem.getLine(new DataLine.Info(kind, format(channels)))), channels);
            } catch (LineUnavailableException | IllegalArgumentException e) {
                why = e;
            }
        }
        throw new IOException(why);
    }

    private static <L extends DataLine> L start(L line, int channels) throws LineUnavailableException {
        int bytes = Adpcm.FRAME * 2 * channels * 4; // 80 ms
        if (line instanceof TargetDataLine t) {
            t.open(format(channels), bytes);
        } else if (line instanceof SourceDataLine s) {
            s.open(format(channels), bytes);
        }
        line.start();
        return line;
    }

    @Override
    public Voice.Mic microphone() throws IOException {
        TargetDataLine line = open(TargetDataLine.class, microphone.get());
        int channels = line.getFormat().getChannels();
        byte[] bytes = new byte[Adpcm.FRAME * 2 * channels];
        return new Voice.Mic() {
            @Override
            public boolean read(short[] sound) {
                if (line.read(bytes, 0, bytes.length) != bytes.length) {
                    return false;
                }
                ByteBuffer b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < sound.length; i++) {
                    sound[i] = channels == 1 ? b.getShort() : (short) ((b.getShort() + b.getShort()) / 2);
                }
                return true;
            }

            @Override
            public void close() {
                line.close();
            }
        };
    }

    @Override
    public Voice.Speaker speaker() throws IOException {
        SourceDataLine line = open(SourceDataLine.class, speaker.get());
        int channels = line.getFormat().getChannels();
        byte[] bytes = new byte[Adpcm.FRAME * 2 * channels];
        return new Voice.Speaker() {
            @Override
            public boolean write(short[] sound) {
                ByteBuffer b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
                for (short s : sound) {
                    for (int c = 0; c < channels; c++) {
                        b.putShort(s);
                    }
                }
                return line.write(bytes, 0, bytes.length) == bytes.length;
            }

            @Override
            public void close() {
                line.close();
            }
        };
    }
}
