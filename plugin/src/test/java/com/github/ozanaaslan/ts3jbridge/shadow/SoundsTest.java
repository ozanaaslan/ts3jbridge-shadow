package com.github.ozanaaslan.ts3jbridge.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SoundsTest {

    @TempDir
    Path packs;

    @Test
    void readsWhatThePackNames() throws Exception {
        Path pack = Files.createDirectories(packs.resolve("default"));
        byte[] half = new byte[44_100]; // half a second at 44.1 kHz, mono
        java.util.Arrays.fill(half, (byte) 16);
        AudioFormat format = new AudioFormat(44_100, 16, 1, true, false);
        for (Path p : new Path[] {pack.resolve("connected.wav"), pack.resolve("neutral_in.wav"), packs.resolve("outside.wav")}) {
            AudioSystem.write(new AudioInputStream(new ByteArrayInputStream(half), format, 22_050), AudioFileFormat.Type.WAVE, p.toFile());
        }
        Files.writeString(pack.resolve("settings.ini"), """
                # CONNECTION_LOST_CONNECTION = play("connected.wav")
                CONNECTION_CONNECTED       = play("connected.wav")
                CHANNEL_CREATED_BY_OTHER =
                IN = play("${clientType}_in.wav")
                SPOKEN = say("Hello")
                OUTSIDE = play("../outside.wav")
                GONE = play("gone.wav")
                """);
        String[] chosen = {"default"};
        Sounds sounds = new Sounds(packs, () -> chosen[0]);
        assertEquals(24_000, sounds.get("CONNECTION_CONNECTED").length, 50);
        assertEquals(4112, sounds.get("CONNECTION_CONNECTED")[12_000], 40);
        assertTrue(sounds.get("IN").length > 0);
        for (String none : new String[] {"CONNECTION_LOST_CONNECTION", "CHANNEL_CREATED_BY_OTHER", "SPOKEN", "OUTSIDE", "GONE", "UNKNOWN"}) {
            assertEquals(0, sounds.get(none).length, none);
        }
        chosen[0] = Sounds.OFF;
        assertEquals(0, sounds.get("CONNECTION_CONNECTED").length);
        chosen[0] = "missing";
        assertEquals(0, sounds.get("CONNECTION_CONNECTED").length);
    }
}
