package com.github.ozanaaslan.ts3jbridge.shadow.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class PermissionsTest {

    private static final List<Integer> NOWHERE = List.of();

    /** Levels, the strongest last. */
    private static List<Permissions.Level> levels(String... all) {
        List<Permissions.Level> l = new ArrayList<>();
        for (String s : all) {
            l.add(new Permissions.Level("Level " + l.size(), Permissions.parse(List.of(s.split(" ")))));
        }
        return l;
    }

    @Test
    void form() {
        for (String good : List.of("*", "-*", "member.*", "-chat.poke", "12:voice.speak", "12:-voice.*", "3:*")) {
            assertEquals(good, Permissions.parse(good).toString());
        }
        for (String bad : List.of("", "-", "a..b", "*.a", "a.*.b", "a*", "x:a", "12:", "--a", "a b", "a.b.", "9999999999:a", "a".repeat(101))) {
            assertNull(Permissions.parse(bad), bad);
        }
    }

    @Test
    void names() {
        var l = levels("chat.* -chat.server member.* -member.kick.* member.kick.channel");
        assertTrue(Permissions.allows(l, "chat.poke", NOWHERE) && !Permissions.allows(l, "chat.server", NOWHERE)); // the exact one
        assertTrue(Permissions.allows(l, "member.ban", NOWHERE) && !Permissions.allows(l, "member.kick.server", NOWHERE)); // the nearest wildcard
        assertTrue(Permissions.allows(l, "member.kick.channel", NOWHERE));
        assertFalse(Permissions.allows(l, "server.edit", NOWHERE) || Permissions.allows(l, "chat", NOWHERE));
        assertFalse(Permissions.allows(levels("a.b -a.b"), "a.b", NOWHERE)); // forbidden before allowed
    }

    @Test
    void levels() {
        assertTrue(Permissions.allows(levels("-chat.server", "*"), "chat.server", NOWHERE)); // what a weak group forbids does not bind an admin
        assertFalse(Permissions.allows(levels("*", "-chat.server"), "chat.server", NOWHERE));
        assertTrue(Permissions.allows(levels("chat.*", "member.ban"), "chat.server", NOWHERE)); // not a word about it: the one below
        Permissions.Decision d = Permissions.decide(levels("chat.*", "-chat.poke"), "chat.poke", NOWHERE);
        assertEquals("Level 1 -chat.poke", d.level().name() + " " + d.grant());
    }

    @Test
    void channels() {
        List<Integer> inside = List.of(7, 3); // 7 is below 3
        var l = levels("voice.speak 3:-voice.* 7:voice.speak");
        assertTrue(Permissions.allows(l, "voice.speak", NOWHERE) && Permissions.allows(l, "voice.speak", inside));
        assertFalse(Permissions.allows(l, "voice.speak", List.of(3)) || Permissions.allows(l, "voice.speak", List.of(8, 3)));
        assertTrue(Permissions.allows(l, "voice.speak", List.of(5)));
        assertTrue(Permissions.allows(levels("3:-*", "voice.speak"), "voice.speak", List.of(3))); // the level goes first
    }

    @Test
    void covers() {
        var l = levels("member.* -member.ban");
        assertTrue(Permissions.covers(l, Permissions.parse("member.move"), NOWHERE) && Permissions.covers(l, Permissions.parse("member.kick.*"), NOWHERE));
        assertFalse(Permissions.covers(l, Permissions.parse("member.*"), NOWHERE) || Permissions.covers(l, Permissions.parse("*"), NOWHERE)); // ban would come with it
        assertFalse(Permissions.covers(l, Permissions.parse("-member.ban"), NOWHERE) || Permissions.covers(l, Permissions.parse("made.up"), NOWHERE));
        assertTrue(Permissions.covers(levels("*"), Permissions.parse("made.up"), NOWHERE));
    }
}
