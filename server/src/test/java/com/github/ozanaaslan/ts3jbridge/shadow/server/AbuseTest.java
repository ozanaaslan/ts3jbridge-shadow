package com.github.ozanaaslan.ts3jbridge.shadow.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** What somebody could do to a server and those on it with a client of their own. */
class AbuseTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SOMEBODY = "A".repeat(27) + "=";

    @TempDir
    Path folder;
    private ConfigurableApplicationContext context;
    private Hub hub;

    @AfterEach
    void stop() {
        context.close();
    }

    private void start(String... more) {
        List<String> all = new java.util.ArrayList<>(List.of("--server.port=0", "--server.address=127.0.0.1", "--shadow.udp=false", "--shadow.data=" + folder.resolve("data")));
        all.addAll(List.of(more));
        context = ShadowServer.start(all.toArray(String[]::new));
        hub = context.getBean(Hub.class);
    }

    private final class Client implements Hub.Wire {
        private final List<JsonNode> got = new CopyOnWriteArrayList<>();
        private final KeyPair keys;
        private final Hub.Guest guest;
        private volatile boolean closed;

        Client(String ip) throws Exception {
            keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            guest = hub.arrived(this, "test", ip);
        }

        private String sign(String text) throws Exception {
            Signature s = Signature.getInstance("Ed25519");
            s.initSign(keys.getPrivate());
            s.update(text.getBytes(StandardCharsets.UTF_8));
            return Secrets.text(s.sign());
        }

        Client login(String name, String password, String teamSpeak) throws Exception {
            tell(Map.of("t", "hello", "v", Hub.VERSION, "key", Secrets.text(keys.getPublic().getEncoded())));
            String nonce = last("prove").path("nonce").asString("");
            String box = Secrets.text(new byte[32]);
            tell(Map.of("t", "login", "address", "test", "signature", sign("shadow-login|test|" + nonce), "password", password, "name", name,
                    "teamSpeak", teamSpeak, "box", box + "." + sign("shadow-box|" + box)));
            return this;
        }

        void tell(Map<String, Object> m) {
            hub.text(guest, JSON.writeValueAsString(m));
        }

        JsonNode last(String kind) {
            return got.stream().filter(m -> m.path("t").asString("").equals(kind)).reduce((a, b) -> b).orElseThrow(() -> new AssertionError("no " + kind + " in " + got));
        }

        boolean in() {
            return got.stream().anyMatch(m -> m.path("t").asString("").equals("welcome"));
        }

        String bye() {
            return last("bye").path("text").asString("");
        }

        @Override
        public void text(String message) {
            got.add(JSON.readTree(message));
        }

        @Override
        public void sound(byte[] packet) { }

        @Override
        public void ping() { }

        @Override
        public void close() {
            closed = true;
        }
    }

    private State state() throws Exception {
        var f = Hub.class.getDeclaredField("state");
        f.setAccessible(true);
        return (State) f.get(hub);
    }

    private static State.Group group(State s, String name) {
        return s.groups.stream().filter(g -> g.name.equals(name)).findFirst().orElseThrow();
    }

    @Test
    void whoGuessesPasswordsOnlyKeepsThemselvesOut() throws Exception {
        start("--shadow.password=right");
        for (int i = 0; i < 30; i++) {
            assertEquals("The password is wrong.", new Client("203.0.113.1").login("Guess", "wrong", "").bye());
        }
        assertTrue(new Client("203.0.113.1").login("Guess", "right", "").bye().startsWith("Too many wrong passwords"));
        assertTrue(new Client("203.0.113.2").login("Friend", "right", "").in());
    }

    @Test
    void passwordsOfTheServerAndOfChannels() throws Exception {
        start();
        Client a = new Client("203.0.113.1").login("Admin", "", "");
        State s = state();
        s.members.get(a.guest.member()).groups.put(s.top().id, 0L);
        a.tell(Map.of("t", "server", "password", "new one"));
        a.tell(Map.of("t", "channel", "name", "Den", "password", "secret"));
        State.Channel den = s.channels.stream().filter(c -> c.name.equals("Den")).findFirst().orElseThrow();
        assertEquals("The password is wrong.", new Client("203.0.113.2").login("B", "old one", "").bye());
        Client b = new Client("203.0.113.2").login("B", "new one", "");
        assertTrue(b.in());
        b.tell(Map.of("t", "join", "channel", den.id, "password", "guess"));
        assertFalse(b.last("unlocked").path("good").asBoolean());
        b.tell(Map.of("t", "join", "channel", den.id, "password", Secrets.word("secret", den.salt)));
        assertTrue(b.last("unlocked").path("good").asBoolean());
        assertEquals(den.id, b.guest.channel());
    }

    @Test
    void aBanDoesNotHitWhoseIdentityWasOnlyNamed() throws Exception {
        start();
        Client admin = new Client("203.0.113.1").login("Admin", "", "");
        State s = state();
        s.members.get(admin.guest.member()).groups.put(s.top().id, 0L);
        Client liar = new Client("203.0.113.2").login("Liar", "", SOMEBODY);
        admin.tell(Map.of("t", "ban", "who", liar.guest.id()));
        assertTrue(liar.closed);
        Client real = new Client("203.0.113.3").login("Real", "", SOMEBODY);
        assertTrue(real.in());

        s.members.values().forEach(m -> m.teamSpeak = ""); // an admin releases it
        String other = "B".repeat(27) + "=";
        Client known = new Client("203.0.113.4").login("Known", "", other);
        admin.tell(Map.of("t", "confirm", "who", known.guest.id(), "on", true));
        admin.tell(Map.of("t", "ban", "who", known.guest.id()));
        assertTrue(new Client("203.0.113.5").login("Again", "", other).bye().startsWith("You are banned")); // confirmed, so it counts
    }

    @Test
    void oneAddressCannotFillTheServer() throws Exception {
        start("--shadow.connections=3");
        for (int i = 0; i < 3; i++) {
            assertFalse(new Client("203.0.113.1").closed);
        }
        Client more = new Client("203.0.113.1");
        assertTrue(more.closed);
        assertTrue(more.bye().startsWith("There are too many connections"));
        assertTrue(new Client("203.0.113.2").login("Friend", "", "").in());
        for (int i = 0; i < 5; i++) {
            assertFalse(new Client("192.168.0.7").closed); // such as a proxy
        }
    }

    @Test
    void oneAddressCannotBringNewPeopleForEver() throws Exception {
        start("--shadow.connections=0");
        for (int i = 0; i < 20; i++) {
            assertTrue(new Client("203.0.113.1").login("New" + i, "", "").in());
        }
        assertTrue(new Client("203.0.113.1").login("New", "", "").bye().startsWith("Too many new people"));
        assertEquals(20, state().members.size());
        assertTrue(new Client("203.0.113.2").login("Friend", "", "").in());
    }

    @Test
    void nobodyGivesWhatAGroupOnlyInherits() throws Exception {
        start();
        Client a = new Client("203.0.113.1").login("Moderator", "", "");
        Client b = new Client("203.0.113.2").login("Friend", "", "");
        State s = state();
        s.members.get(a.guest.member()).groups.put(group(s, "Moderator").id, 0L);
        State.Group strong = new State.Group();
        strong.id = s.server.next++;
        strong.name = "Strong";
        strong.rank = 10;
        strong.nodes.add("server.edit");
        State.Group child = new State.Group();
        child.id = s.server.next++;
        child.name = "Child";
        child.rank = 20;
        child.parent = strong.id;
        s.groups.addAll(List.of(strong, child));
        Map<String, Object> give = Map.of("t", "group", "who", b.guest.id(), "group", child.id, "on", true);
        a.tell(give);
        assertTrue(s.members.get(b.guest.member()).groups.isEmpty());
        assertTrue(a.last("event").path("text").asString("").contains("server.edit"));

        child.parent = group(s, "Everybody").id; // what everybody has is no reason against it
        a.tell(give);
        assertTrue(s.members.get(b.guest.member()).groups.containsKey(child.id));
    }
}
