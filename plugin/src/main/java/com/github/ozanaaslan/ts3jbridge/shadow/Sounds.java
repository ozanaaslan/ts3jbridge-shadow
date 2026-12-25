package com.github.ozanaaslan.ts3jbridge.shadow;

import com.github.ozanaaslan.ts3jbridge.api.audio.AudioClip;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** TeamSpeak's own sounds, read from the installed client. The names are those in the settings.ini of its sound packs. */
final class Sounds {

    static final String OFF = "None";
    private static final Pattern LINE = Pattern.compile("(?m)^\\s*([A-Z_]+)\\s*=\\s*play\\(\"([^\"]+)\"\\)");
    private static final short[] NOTHING = new short[0];

    private final Path packs;
    private final Supplier<String> pack;
    private final Map<String, short[]> loaded = new HashMap<>();
    private Map<String, String> files = Map.of();
    private String from = "";

    /** @param pack name of the folder, or {@link #OFF} */
    Sounds(Path packs, Supplier<String> pack) {
        this.packs = packs;
        this.pack = pack;
    }

    /** 48 kHz mono; empty if this pack has none for it. */
    synchronized short[] get(String event) {
        String now = pack.get();
        if (now.equals(OFF)) {
            return NOTHING;
        }
        Path folder = packs.resolve(now).normalize();
        if (!now.equals(from)) {
            from = now;
            loaded.clear();
            files = new HashMap<>();
            try {
                Matcher m = LINE.matcher(new String(Files.readAllBytes(folder.resolve("settings.ini")), StandardCharsets.ISO_8859_1));
                while (m.find()) {
                    files.put(m.group(1), m.group(2).replace("${clientType}", "neutral"));
                }
            } catch (IOException e) {
                // then it is quiet
            }
        }
        return loaded.computeIfAbsent(event, k -> {
            String name = files.get(k);
            Path file = name == null ? null : folder.resolve(name).normalize();
            if (file == null || !file.startsWith(folder) || !Files.isRegularFile(file)) {
                return NOTHING;
            }
            try {
                AudioClip clip = AudioClip.load(file);
                short[] out = new short[Math.min(clip.frames(), 48_000 * 10)];
                for (int i = 0; i < out.length; i++) {
                    out[i] = (short) clip.sample(i, 0, 1);
                }
                return out;
            } catch (IOException | RuntimeException e) {
                return NOTHING;
            }
        });
    }
}
