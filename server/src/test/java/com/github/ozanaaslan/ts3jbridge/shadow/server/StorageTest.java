package com.github.ozanaaslan.ts3jbridge.shadow.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;

class StorageTest {

    @TempDir
    Path data;

    private ConfigurableApplicationContext start() {
        return ShadowServer.start("--server.port=0", "--server.address=127.0.0.1", "--shadow.udp=false", "--shadow.tls=off", "--shadow.data=" + data);
    }

    @Test
    void keepsWhatChangedAndForgetsWhatIsGone() {
        try (var context = start()) {
            Storage storage = context.getBean(Storage.class);
            State s = storage.read();
            assertEquals(List.of("Everybody", "Moderator", "Server Admin", "Channel Admin", "Voice"), s.groups.stream().map(g -> g.name).toList());
            assertEquals(Set.of("*"), s.groups.get(2).nodes);
            s.server.welcome = "Hello \u00e4\u20ac";
            s.groups.get(1).nodes = new TreeSet<>(Set.of("member.ban", "12:-voice.speak"));
            State.Member m = s.member("somebody");
            m.groups.putAll(java.util.Map.of(s.groups.get(1).id, 0L, s.groups.get(2).id, 99L));
            m.nodes.put("files.*", 7L);
            State.Ban b = new State.Ban();
            b.id = s.server.next++;
            b.member = "else";
            s.bans.add(b);
            storage.write(storage.changes(s));

            m.groups.remove(s.groups.get(1).id);
            s.groups.remove(1);
            s.bans.clear();
            s.keys.clear();
            storage.write(storage.changes(s));

            s.channels.get(0).topic = "x".repeat(501); // too long for the database: nothing of this is written
            s.server.name = "Never";
            assertThrows(RuntimeException.class, () -> storage.write(storage.changes(s)));
            s.channels.get(0).topic = "short"; // but afterwards everything
            s.server.name = "New";
            storage.write(storage.changes(s));
        }
        try (var context = start()) {
            State s = context.getBean(Storage.class).read();
            assertEquals("New", s.server.name);
            assertEquals("Hello \u00e4\u20ac", s.server.welcome);
            assertEquals("short", s.channels.get(0).topic);
            assertEquals(List.of("Everybody", "Server Admin", "Channel Admin", "Voice"), s.groups.stream().map(g -> g.name).toList());
            assertEquals(java.util.Map.of(s.groups.get(1).id, 99L), s.members.get("somebody").groups);
            assertEquals(java.util.Map.of("files.*", 7L), s.members.get("somebody").nodes);
            assertFalse(s.members.get("somebody").confirmed);
            assertTrue(s.bans.isEmpty() && s.keys.isEmpty());
        }
    }
}
