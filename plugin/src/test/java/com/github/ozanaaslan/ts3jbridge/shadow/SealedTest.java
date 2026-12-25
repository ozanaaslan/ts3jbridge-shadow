package com.github.ozanaaslan.ts3jbridge.shadow;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.XECPrivateKey;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SealedTest {

    @TempDir
    Path folder;

    @Test
    void x25519AsOthersHaveIt() throws Exception {
        HexFormat hex = HexFormat.of();
        assertEquals("f8a9535a2d2ff605e8e144d54f4ef5c62313a2055dbb21fddd3fd9c299eb015d", // from OpenSSL
                hex.formatHex(Sealed.open(hex.parseHex("77076d0a7318a57d3c16c17251b26645df4c2f92ebc0992ac177fba51db92c2a"))));
        for (int i = 0; i < 20; i++) {
            KeyPair pair = KeyPairGenerator.getInstance("X25519").generateKeyPair();
            byte[] encoded = pair.getPublic().getEncoded();
            assertArrayEquals(Arrays.copyOfRange(encoded, encoded.length - 32, encoded.length), Sealed.open(((XECPrivateKey) pair.getPrivate()).getScalar().orElseThrow()));
        }
    }

    @Test
    void messages() throws Exception {
        Identity a = Identity.in(folder.resolve("a"));
        Identity b = Identity.in(folder.resolve("b"));
        Identity c = Identity.in(folder.resolve("c"));
        String sealed = Sealed.seal(a, Sealed.card(b), b.member(), "Grüße 🎸");
        assertEquals("Grüße 🎸", Sealed.open(b, Sealed.card(a), a.member(), sealed));
        assertNotEquals(sealed, Sealed.seal(a, Sealed.card(b), b.member(), "Grüße 🎸"));
        assertEquals(sealed.length(), Sealed.seal(a, Sealed.card(b), b.member(), "hi").length()); // the length tells little
        assertThrows(IOException.class, () -> Sealed.open(c, Sealed.card(a), a.member(), sealed)); // not for them
        assertThrows(IOException.class, () -> Sealed.open(b, Sealed.card(c), c.member(), sealed)); // not from them
        assertThrows(IOException.class, () -> Sealed.seal(a, Sealed.card(c), b.member(), "x"));    // the server gave another key
        Sealed.Card mixed = new Sealed.Card(Sealed.card(b).key(), Sealed.card(c).box());
        assertThrows(IOException.class, () -> Sealed.seal(a, mixed, b.member(), "x"));
        byte[] changed = Identity.bytes(sealed);
        changed[60] ^= 1;
        assertThrows(IOException.class, () -> Sealed.open(b, Sealed.card(a), a.member(), Identity.text(changed)));
        assertArrayEquals(a.box(), Identity.in(folder.resolve("a")).box());
        assertFalse(Arrays.equals(a.box(), b.box()));
    }

    @Test
    void files() throws Exception {
        byte[] key = Sealed.random(32);
        for (int size : new int[] {0, 1, 65_535, 65_536, 65_537, 200_000}) {
            Path from = Files.write(folder.resolve("from"), Sealed.random(size));
            Path sealed = folder.resolve("sealed");
            Path to = folder.resolve("to");
            Sealed.seal(key, from, sealed);
            assertEquals(Sealed.sealedSize(size), Files.size(sealed));
            assertEquals(size, Sealed.openSize(Files.size(sealed)));
            Sealed.open(key, sealed, to);
            assertArrayEquals(Files.readAllBytes(from), Files.readAllBytes(to));
            if (size > 65_536) { // the end is missing
                Files.write(sealed, Arrays.copyOf(Files.readAllBytes(sealed), 65_536 + 16));
                assertThrows(IOException.class, () -> Sealed.open(key, sealed, to));
                assertFalse(Files.exists(to));
            }
        }
    }
}
