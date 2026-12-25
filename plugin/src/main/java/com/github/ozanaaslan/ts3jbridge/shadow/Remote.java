package com.github.ozanaaslan.ts3jbridge.shadow;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The connection to a Shadow server: a web socket with TLS for everything, and UDP for the sound where it gets through.
 * About the certificate see {@link Trust}.
 */
final class Remote implements Voice.Way, AutoCloseable {

    /** @param key a privilege key, or empty */
    record Login(Address address, String name, String password, String key, String teamSpeak) {}

    interface Events {
        /** Any message of the server, see the server's class Hub. */
        void message(String kind, Map<String, Object> message);

        /** Once, also if it never began. @param again whether trying again makes sense */
        void ended(String why, boolean again);

        /** The server shows another certificate than before. Afterwards comes {@link #ended}. */
        void changed(String fingerprint);

        /** Remember this one for the address. */
        void trusted(String fingerprint);
    }

    private static final String CLIENT = "Shadow 0.1.0";
    private static final int VERSION = 2; // with Opus and channels that encrypt
    private static final int HEAD = 12;
    private static final Object END = new Object();
    private static final Voice.Packet OVER = new Voice.Packet(0, new byte[0]);
    private static final byte[] HERE = {1};

    private final Login login;
    private volatile Address way; // where the connection really goes, see Tunnels
    private final Identity identity;
    private final String known;
    private final Events events;
    private final LinkedBlockingQueue<Object> out = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<Voice.Packet> sound = new LinkedBlockingQueue<>(400);
    private volatile String seen = "";
    private volatile boolean closed;
    private volatile boolean told;
    private volatile boolean welcome;
    // UDP
    private volatile DatagramSocket socket;
    private int session;
    private byte[] up;
    private byte[] down;
    private final AtomicLong sent = new AtomicLong();
    private volatile long answered; // nanoTime of the last answer, 0: never

    /** @param known fingerprint from last time, or empty */
    Remote(Login login, Identity identity, String known, Events events) {
        this.login = login;
        this.identity = identity;
        this.known = known;
        this.events = events;
        Thread t = new Thread(this::run, "shadow-server");
        t.setDaemon(true);
        t.start();
    }

    private void run() {
        String why = "The connection was lost.";
        try (HttpClient client = HttpClient.newBuilder().sslContext(Trust.context(known, fingerprint -> seen = fingerprint)).connectTimeout(Duration.ofSeconds(10)).build()) {
            WebSocket ws;
            try {
                way = Tunnels.way(login.address());
            } catch (IOException e) {
                end(e.getMessage(), true);
                return;
            }
            try {
                ws = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(10)).buildAsync(way.uri(), new Listener()).get(20, TimeUnit.SECONDS);
            } catch (ExecutionException | java.util.concurrent.TimeoutException e) {
                boolean other = !seen.isEmpty() && !known.isEmpty() && !seen.equals(known);
                if (other && !closed) {
                    events.changed(seen);
                }
                end(other ? "The certificate of this server is not the one from last time." : "The server cannot be reached.", !other);
                client.shutdownNow();
                return;
            }
            say("t", "hello", "v", VERSION, "key", identity.key());
            try {
                while (true) {
                    Object next = out.poll(10, TimeUnit.SECONDS);
                    if (next == END) {
                        ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(2, TimeUnit.SECONDS);
                        break;
                    }
                    if (next instanceof byte[] packet) {
                        ws.sendBinary(ByteBuffer.wrap(packet), true).get(15, TimeUnit.SECONDS);
                    } else {
                        ws.sendText(next == null ? Json.write("t", "here") : (String) next, true).get(15, TimeUnit.SECONDS);
                    }
                }
            } catch (ExecutionException | java.util.concurrent.TimeoutException e) {
                // it is gone
            }
            ws.abort();
            client.shutdownNow();
        } catch (InterruptedException | GeneralSecurityException | RuntimeException e) {
            why = "The connection failed: " + e.getMessage();
        } finally {
            end(why, true);
        }
    }

    private void end(String why, boolean again) {
        synchronized (this) {
            if (told) {
                return;
            }
            told = true;
        }
        boolean mine = closed;
        shut();
        if (!mine) {
            events.ended(why, again);
        }
    }

    private void shut() {
        closed = true;
        out.add(END);
        sound.clear();
        sound.offer(OVER);
        DatagramSocket s = socket;
        if (s != null) {
            s.close();
        }
    }

    /** The user leaves; no event follows. */
    @Override
    public void close() {
        shut();
    }

    void say(Object... pairs) {
        out.add(Json.write(pairs));
    }

    // ---- messages

    private final class Listener implements WebSocket.Listener {
        private final StringBuilder text = new StringBuilder();
        private ByteBuffer binary = ByteBuffer.allocate(2048);

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            if (text.length() + data.length() > 4_000_000) {
                ws.abort();
                out.add(END);
                return null;
            }
            text.append(data);
            if (last) {
                String all = text.toString();
                text.setLength(0);
                try {
                    received(Json.read(all));
                } catch (IllegalArgumentException e) {
                    // not understood
                }
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
            if (data.remaining() <= binary.remaining()) {
                binary.put(data);
            }
            if (last) {
                binary.flip();
                byte[] packet = new byte[binary.remaining()];
                binary.get(packet);
                binary.clear();
                heard(packet);
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            out.add(END);
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            out.add(END);
        }
    }

    private void received(Map<String, Object> m) {
        String kind = Json.text(m, "t");
        switch (kind) {
            case "prove" -> {
                String address = login.address().toString();
                try {
                    Sealed.Card card = Sealed.card(identity);
                    say("t", "login", "address", address, "box", card.box(), "client", CLIENT, "platform", System.getProperty("os.name", ""), "signature", identity.sign("shadow-login|" + address + "|" + Json.text(m, "nonce")),
                            "name", login.name(), "password", login.password(), "key", login.key(), "teamSpeak", login.teamSpeak());
                } catch (IOException e) {
                    end(e.getMessage(), false);
                }
                return;
            }
            case "welcome" -> {
                welcome = true;
                if (!seen.equals(known)) {
                    events.trusted(seen);
                }
                Map<String, Object> udp = Json.map(m, "udp");
                if (!udp.isEmpty()) {
                    udp(udp);
                }
            }
            case "bye" -> {
                end(Json.text(m, "text"), Json.yes(m, "again"));
                return;
            }
            default -> { }
        }
        if (!closed) {
            events.message(kind, m);
        }
    }

    // ---- sound

    private void heard(byte[] packet) {
        if (packet.length > 4 && !closed) {
            byte[] data = java.util.Arrays.copyOfRange(packet, 4, packet.length);
            sound.offer(new Voice.Packet(ByteBuffer.wrap(packet).getInt(), data));
        }
    }

    @Override
    public Voice.Packet receive() throws IOException {
        try {
            Voice.Packet p = sound.take();
            if (p == OVER) {
                sound.offer(OVER);
                throw new IOException("closed");
            }
            return p;
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
    }

    @Override
    public void send(byte[] packet) {
        if (!welcome || closed) {
            return;
        }
        if (overUdp()) {
            datagram(packet);
        } else if (out.size() < 25) {
            out.add(packet);
        }
    }

    boolean overUdp() {
        long last = answered;
        return last != 0 && System.nanoTime() - last < 25_000_000_000L;
    }

    private void udp(Map<String, Object> m) {
        try {
            session = (int) Json.big(m, "session");
            up = Identity.bytes(Json.text(m, "up"));
            down = Identity.bytes(Json.text(m, "down"));
            String host = way.host().replaceAll("[\\[\\]]", "");
            DatagramSocket s = new DatagramSocket();
            s.connect(new InetSocketAddress(host, way.port())); // the port the user knows: a router may translate it
            s.setReceiveBufferSize(1 << 18);
            socket = s;
        } catch (IOException | RuntimeException e) {
            return; // then over the web socket
        }
        thread("shadow-udp", this::listen);
        thread("shadow-udp-ask", () -> {
            boolean had = false;
            try {
                for (int i = 0; !closed; i++) {
                    boolean works = overUdp();
                    datagram(works ? HERE : new byte[0]);
                    if (had && !works) {
                        say("t", "udp", "on", false); // the server must not trust in it any more either
                    }
                    had = works;
                    Thread.sleep(works ? 8000 : i < 10 ? 500 : 15_000);
                }
            } catch (InterruptedException e) {
                // the end
            }
        });
    }

    private static void thread(String name, Runnable what) {
        Thread t = new Thread(what, name);
        t.setDaemon(true);
        t.start();
    }

    private static byte[] crypt(int mode, byte[] key, byte[] head, byte[] body, int from, int length) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, head, 0, HEAD));
        c.updateAAD(head, 0, HEAD);
        return c.doFinal(body, from, length);
    }

    private void datagram(byte[] packet) {
        try {
            byte[] head = ByteBuffer.allocate(HEAD).putInt(session).putLong(sent.incrementAndGet()).array();
            byte[] body = crypt(Cipher.ENCRYPT_MODE, up, head, packet, 0, packet.length);
            byte[] all = ByteBuffer.allocate(HEAD + body.length).put(head).put(body).array();
            socket.send(new DatagramPacket(all, all.length));
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            // lost
        }
    }

    private void listen() {
        byte[] space = new byte[2048];
        long highest = 0;
        long before = 0;
        while (!closed) {
            try {
                DatagramPacket p = new DatagramPacket(space, space.length);
                socket.receive(p);
                if (p.getLength() < HEAD + 16 || ByteBuffer.wrap(space).getInt() != session) {
                    continue;
                }
                byte[] body = crypt(Cipher.DECRYPT_MODE, down, space, space, HEAD, p.getLength() - HEAD);
                long counter = ByteBuffer.wrap(space).getLong(4);
                long ago = highest - counter;
                if (ago >= 64 || ago >= 0 && (before >> ago & 1) != 0) {
                    continue; // it was here before
                }
                if (ago < 0) {
                    before = ago <= -64 ? 1 : before << -ago | 1;
                    highest = counter;
                } else {
                    before |= 1L << ago;
                }
                boolean first = answered == 0;
                answered = System.nanoTime() | 1;
                if (first) {
                    datagram(HERE); // now the server may use it too
                }
                heard(body);
            } catch (GeneralSecurityException e) {
                // not from the server
            } catch (IOException e) {
                try {
                    Thread.sleep(50); // nobody listens there, says the system
                } catch (InterruptedException x) {
                    return;
                }
            }
        }
    }
}
