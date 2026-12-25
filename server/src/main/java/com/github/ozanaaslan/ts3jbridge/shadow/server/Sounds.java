package com.github.ozanaaslan.ts3jbridge.shadow.server;

import java.time.Duration;
import java.util.List;
import java.util.function.BiPredicate;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** The soundboard that everybody on the server shares. The sounds come in the form in which people also speak. */
@Component
@RestController
class Sounds {

    static final int FRAME = 8 + 480; // bytes for 20 ms, as in the clients
    static final int LARGEST = 1_000_000;

    /** @param member who brought it */
    record Sound(String id, String name, String member, int milliseconds, long time) {}

    private final Tables.Sounds table;
    private final ServerSettings.Sounds settings;
    private final List<Sound> all = new java.util.concurrent.CopyOnWriteArrayList<>();

    Sounds(Tables.Sounds table, ServerSettings settings) {
        this.table = table;
        this.settings = settings.sounds();
        table.known().forEach(s -> all.add(new Sound((String) s[0], (String) s[1], (String) s[2], (int) s[3], (long) s[4])));
    }

    int most() {
        return Math.max(0, settings.most());
    }

    /** Seconds of one sound. */
    int longest() {
        return Math.clamp(settings.seconds(), 1, LARGEST / FRAME / 50);
    }

    List<Sound> all() {
        return List.copyOf(all);
    }

    Sound get(String id) {
        return all.stream().filter(s -> s.id.equals(id)).findFirst().orElse(null);
    }

    /** Takes a sound that somebody brings; false if it is none, or too much. */
    BiPredicate<String, byte[]> keep(String name, String member) {
        return (id, data) -> {
            if (data.length == 0 || data.length % FRAME != 0 || data.length / FRAME > longest() * 50) {
                return false;
            }
            for (int i = 0; i < data.length; i += FRAME) {
                if (data[i] != 1 || data[i + 7] < 0 || data[i + 7] > 88) {
                    return false;
                }
            }
            State.Sound s = new State.Sound();
            s.id = id;
            s.name = name;
            s.member = member;
            s.milliseconds = data.length / FRAME * 20;
            s.time = System.currentTimeMillis();
            s.data = data;
            synchronized (this) {
                if (all.size() >= most()) {
                    return false;
                }
                table.save(s);
                all.add(new Sound(s.id, s.name, s.member, s.milliseconds, s.time));
            }
            return true;
        };
    }

    /** Not under the lock of the hub: it waits for the database. */
    synchronized void rename(String id, String name) {
        table.rename(id, name);
        all.replaceAll(s -> s.id.equals(id) ? new Sound(id, name, s.member, s.milliseconds, s.time) : s);
    }

    synchronized void delete(String id) {
        table.remove(id);
        all.removeIf(s -> s.id.equals(id));
    }

    /** Whoever knows the ID has been on the server. */
    @GetMapping("/sounds/{id}")
    ResponseEntity<byte[]> sound(@PathVariable("id") String id) {
        return table.findById(id).map(s -> ResponseEntity.ok().header("X-Content-Type-Options", "nosniff").header("X-Robots-Tag", "noindex")
                .cacheControl(CacheControl.maxAge(Duration.ofDays(1)).cachePrivate()).contentType(MediaType.APPLICATION_OCTET_STREAM).body(s.data))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }
}
