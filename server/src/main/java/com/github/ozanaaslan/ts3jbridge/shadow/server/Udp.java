package com.github.ozanaaslan.ts3jbridge.shadow.server;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Sound over UDP: number of the session (4 bytes), counter (8 bytes), then the packet, encrypted with AES-GCM. The keys, one
 * for each direction, reach the client over the encrypted connection. The first right packet tells where the client is.
 * An empty packet asks whether UDP works, one with a single byte says that the answer came; both are answered with an empty one.
 */
final class Udp implements AutoCloseable {

    static final int HEAD = 12;

    /** One client. */
    static final class Session {
        final int number;
        final byte[] up = Secrets.random(16);
        final byte[] down = Secrets.random(16);
        final Hub.Guest guest;
        private final AtomicLong sent = new AtomicLong();
        private long highest; // of the counters that came; with the 64 before it
        private long before;
        volatile SocketAddress address;
        volatile boolean hears; // they said that ours arrive too

        Session(int number, Hub.Guest guest) {
            this.number = number;
            this.guest = guest;
        }

        /** False if this packet was here before. */
        synchronized boolean fresh(long counter) {
            if (counter > highest) {
                long by = counter - highest;
                before = by >= 64 ? 0 : before << by;
                before |= 1;
                highest = counter;
                return true;
            }
            long ago = highest - counter;
            if (ago >= 64 || (before >> ago & 1) != 0) {
                return false;
            }
            before |= 1L << ago;
            return true;
        }
    }

    private final Hub hub;
    private final DatagramSocket socket;
    private final Map<Integer, Session> sessions = new ConcurrentHashMap<>();

    Udp(int port, Hub hub) throws IOException {
        this.hub = hub;
        socket = new DatagramSocket(port);
        socket.setReceiveBufferSize(1 << 20);
        socket.setSendBufferSize(1 << 20);
        Thread t = new Thread(this::listen, "shadow-udp");
        t.setDaemon(true);
        t.start();
    }

    Session open(Hub.Guest guest) {
        while (true) {
            Session s = new Session(ByteBuffer.wrap(Secrets.random(4)).getInt(), guest);
            if (sessions.putIfAbsent(s.number, s) == null) {
                return s;
            }
        }
    }

    void close(Session s) {
        if (s != null) {
            sessions.remove(s.number);
        }
    }

    static byte[] crypt(int mode, byte[] key, byte[] head, byte[] body, int from, int length) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, head, 0, HEAD));
        c.updateAAD(head, 0, HEAD);
        return c.doFinal(body, from, length);
    }

    private void listen() {
        byte[] space = new byte[2048];
        while (!socket.isClosed()) {
            try {
                DatagramPacket p = new DatagramPacket(space, space.length);
                socket.receive(p);
                Session s = p.getLength() < HEAD + 16 ? null : sessions.get(ByteBuffer.wrap(space).getInt());
                if (s == null) {
                    continue;
                }
                byte[] body = crypt(Cipher.DECRYPT_MODE, s.up, space, space, HEAD, p.getLength() - HEAD);
                if (!s.fresh(ByteBuffer.wrap(space).getLong(4))) {
                    continue;
                }
                s.address = p.getSocketAddress(); // also after they got another one
                if (body.length <= 1) {
                    s.hears = body.length == 1;
                    send(s, new byte[0]);
                } else {
                    hub.sound(s.guest, body);
                }
            } catch (GeneralSecurityException | RuntimeException e) {
                // not from one of ours
            } catch (IOException e) {
                // one client is gone, or the server stops
            }
        }
    }

    /** False if this client has not come over UDP yet. */
    boolean send(Session s, byte[] packet) {
        SocketAddress to = s == null ? null : s.address;
        if (to == null) {
            return false;
        }
        try {
            byte[] head = ByteBuffer.allocate(HEAD).putInt(s.number).putLong(s.sent.incrementAndGet()).array();
            byte[] body = crypt(Cipher.ENCRYPT_MODE, s.down, head, packet, 0, packet.length);
            byte[] all = ByteBuffer.allocate(HEAD + body.length).put(head).put(body).array();
            socket.send(new DatagramPacket(all, all.length, to));
        } catch (GeneralSecurityException | IOException e) {
            // lost, like others on the way
        }
        return true;
    }

    @Override
    public void close() {
        socket.close();
    }
}
