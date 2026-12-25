package com.github.ozanaaslan.ts3jbridge.shadow.server;

import computer.iroh.Accepting;
import computer.iroh.BiStream;
import computer.iroh.Connection;
import computer.iroh.Endpoint;
import computer.iroh.EndpointOptions;
import computer.iroh.EndpointTicket;
import computer.iroh.Incoming;
import computer.iroh.Iroh_ffiKt;
import computer.iroh.RecvStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import kotlin.coroutines.Continuation;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlinx.coroutines.BuildersKt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lets people in without an open port at the router: they reach this server by an ID, with iroh. What comes through is
 * passed on to the server's own port, still with its TLS, so the relays on the way cannot read it. The ID stays the same,
 * also after a restart, until an admin wants a new one.
 */
final class Tunnel implements AutoCloseable {

    /** In place of an IP address, for everybody who comes through it. */
    static final String FROM = "tunnel";

    private static final Logger LOG = LoggerFactory.getLogger(Tunnel.class);
    private static final byte[] PROTOCOL = "ts3jbridge/shadow/1".getBytes(StandardCharsets.UTF_8); // the same in the module
    private static final int PIECE = 1 << 16;
    private static final int MOST = 300; // computers at the same time
    private static final long STREAMS = 32; // of one of them
    private static final Method READ = method(RecvStream.class, "read-"); // Java cannot write these names
    private static final Method LIMIT = method(Connection.class, "setMaxConcurrentBiStreams-");
    private static final Set<Integer> PORTS = ConcurrentHashMap.newKeySet(); // from which it connects to the server

    private final Path file;
    private final InetSocketAddress server;
    private final Set<Connection> open = ConcurrentHashMap.newKeySet();
    private byte[] key;
    private boolean on;
    private boolean over;
    private volatile Endpoint endpoint;
    private volatile String address = "";

    /** @param server where it listens on this computer */
    Tunnel(Path data, InetSocketAddress server) {
        file = data.resolve("tunnel.properties");
        this.server = server;
        Properties p = new Properties();
        if (Files.exists(file)) {
            try (InputStream in = Files.newInputStream(file)) {
                p.load(in);
                key = Base64.getDecoder().decode(p.getProperty("key", ""));
                key = key.length == 32 ? key : null;
                on = key != null && p.getProperty("on", "").equals("true");
            } catch (IOException | IllegalArgumentException e) {
                LOG.warn("{} cannot be read, so the tunnel is off: {}", file, e.getMessage());
            }
        }
    }

    /** Whether this connection to the server came out of the tunnel. */
    static boolean through(String ip, int port) {
        return PORTS.contains(port) && ip != null && (ip.equals("127.0.0.1") || ip.equals("::1") || ip.equals("0:0:0:0:0:0:0:1"));
    }

    /** Such as abc....iroh, or empty while it is off. */
    String address() {
        return address;
    }

    /** It was on when the server stopped, or still is. */
    synchronized boolean wanted() {
        return on && !over;
    }

    /** Takes some seconds. @param fresh with a new ID, the old link then leads nowhere */
    synchronized void start(boolean fresh) throws IOException {
        if (over || endpoint != null && !fresh) {
            return;
        }
        end();
        if (key == null || fresh) {
            key = Secrets.random(32);
        }
        String local = System.getProperty("shadow.tunnel.local"); // for tests: only at this address, without the servers of iroh
        EndpointOptions options = new EndpointOptions();
        options.setPreset(local != null ? Iroh_ffiKt.presetMinimal() : Iroh_ffiKt.presetN0());
        options.setBindAddr(local);
        options.setAlpns(List.of(PROTOCOL));
        options.setSecretKey(key);
        Endpoint made;
        try {
            made = run(k -> Endpoint.Companion.bind(options, k));
        } catch (LinkageError e) {
            throw new IOException("iroh does not run on this system: " + e.getMessage(), e);
        }
        endpoint = made;
        Thread.ofVirtual().name("shadow-tunnel").start(() -> accept(made));
        if (local != null) {
            try {
                System.setProperty("shadow.tunnel.ticket", EndpointTicket.Companion.fromAddr(made.addr()).toString());
            } catch (computer.iroh.IrohException e) {
                throw new IOException(e);
            }
        } else {
            Thread wait = Thread.ofPlatform().daemon().name("shadow-tunnel-online").start(() -> {
                try {
                    Tunnel.<Object>run(k -> made.online(k));
                } catch (IOException e) {
                    // it goes on trying by itself
                }
            });
            try {
                wait.join(8000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (wait.isAlive()) {
                wait.interrupt();
                LOG.warn("The servers of iroh did not answer yet; without them nobody finds the tunnel");
            }
        }
        address = name(made.id().toBytes()) + ".iroh";
        on = true;
        keep();
        LOG.info("The tunnel is open");
    }

    /** Everybody who came through it is gone then. */
    synchronized void stop() throws IOException {
        on = false;
        end();
        keep();
        LOG.info("The tunnel is closed");
    }

    private void end() {
        address = "";
        Endpoint e = endpoint;
        endpoint = null;
        if (e != null) {
            open.forEach(Tunnel::shut);
            try {
                Tunnel.<Object>run(k -> e.shutdown(k));
            } catch (IOException x) {
                // closed anyway
            }
            e.destroy(); // gives the port back
        }
    }

    /** With the server; the next time it is open again. */
    @Override
    public synchronized void close() {
        over = true;
        end();
    }

    private void keep() throws IOException {
        if (key == null) {
            return;
        }
        if (!Files.exists(file)) {
            Files.createFile(file);
        }
        Storage.onlyOwner(file); // before the key is in it
        Properties p = new Properties();
        p.setProperty("key", Base64.getEncoder().encodeToString(key));
        p.setProperty("on", String.valueOf(on));
        try (OutputStream out = Files.newOutputStream(file)) {
            p.store(out, "The ID of the tunnel. Whoever has this key can pretend to be this server's tunnel.");
        }
    }

    /** Base32 in small letters, 52 for 32 bytes. */
    static String name(byte[] id) {
        StringBuilder s = new StringBuilder();
        int bits = 0;
        int have = 0;
        for (byte b : id) {
            bits = bits << 8 | b & 0xff;
            for (have += 8; have >= 5; have -= 5) {
                s.append("abcdefghijklmnopqrstuvwxyz234567".charAt(bits >> have - 5 & 31));
            }
            bits &= (1 << have) - 1;
        }
        return have == 0 ? s.toString() : s.append("abcdefghijklmnopqrstuvwxyz234567".charAt(bits << 5 - have & 31)).toString();
    }

    // ---- what comes through

    private void accept(Endpoint at) {
        while (endpoint == at) {
            try {
                Incoming next = run(k -> at.acceptNext(k));
                if (next == null) {
                    return;
                }
                Thread.ofVirtual().name("shadow-tunnel-in").start(() -> arrived(at, next));
            } catch (IOException e) {
                if (at.isClosed()) {
                    return;
                }
            }
        }
    }

    private void arrived(Endpoint at, Incoming next) {
        Connection c = null;
        try (DatagramSocket udp = new DatagramSocket(new InetSocketAddress(server.getAddress(), 0))) {
            Accepting a = run(k -> next.accept(k));
            Connection made = c = run(k -> a.connect(k));
            open.add(made);
            if (endpoint != at || open.size() > MOST) {
                return;
            }
            LIMIT.invoke(made, STREAMS);
            udp.connect(server);
            Thread.ofVirtual().name("shadow-tunnel-udp").start(() -> packets(made, udp));
            Thread.ofVirtual().name("shadow-tunnel-udp-back").start(() -> answers(made, udp));
            while (true) {
                BiStream stream = run(k -> made.acceptBi(k));
                Thread.ofVirtual().name("shadow-tunnel-tcp").start(() -> pass(stream));
            }
        } catch (IOException | ReflectiveOperationException e) {
            // they are gone
        } finally {
            if (c != null) {
                open.remove(c);
                shut(c);
            }
        }
    }

    private static void shut(Connection c) {
        try {
            c.close(0L, new byte[0]);
        } catch (computer.iroh.IrohException | RuntimeException e) {
            // it was closed already
        }
    }

    private void pass(BiStream far) {
        int port = 0;
        try (Socket s = new Socket()) {
            s.bind(new InetSocketAddress(server.getAddress(), 0));
            port = s.getLocalPort();
            PORTS.add(port); // before the server sees it
            s.connect(server, 5000);
            Thread back = Thread.ofVirtual().name("shadow-tunnel-back").start(() -> {
                try {
                    InputStream in = s.getInputStream();
                    byte[] some = new byte[PIECE];
                    for (int n = in.read(some); n >= 0; n = in.read(some)) {
                        byte[] piece = Arrays.copyOf(some, n);
                        Tunnel.<Object>run(k -> far.send().writeAll(piece, k));
                    }
                    Tunnel.<Object>run(k -> far.send().finish(k));
                } catch (IOException e) {
                    try {
                        s.close();
                    } catch (IOException x) {
                        // it is
                    }
                }
            });
            OutputStream out = s.getOutputStream();
            for (byte[] piece = read(far.recv()); piece.length > 0; piece = read(far.recv())) {
                out.write(piece);
            }
            s.shutdownOutput();
            back.join();
        } catch (IOException | InterruptedException e) {
            // broken off
        } finally {
            PORTS.remove(port);
        }
    }

    private static void packets(Connection c, DatagramSocket udp) {
        while (!udp.isClosed()) {
            try {
                byte[] packet = Tunnel.<byte[]>run(k -> c.readDatagram(k));
                udp.send(new DatagramPacket(packet, packet.length));
            } catch (IOException e) {
                if (c.closeReason() != null) {
                    return;
                }
            }
        }
    }

    private static void answers(Connection c, DatagramSocket udp) {
        byte[] space = new byte[2048];
        while (!udp.isClosed()) {
            try {
                DatagramPacket p = new DatagramPacket(space, space.length);
                udp.receive(p);
                c.sendDatagram(Arrays.copyOf(space, p.getLength()));
            } catch (IOException | computer.iroh.IrohException e) {
                // lost, as packets may be, or over
            }
        }
    }

    // ---- iroh is written for Kotlin

    private static Method method(Class<?> of, String start) {
        return Arrays.stream(of.getMethods()).filter(m -> m.getName().startsWith(start)).findFirst().orElseThrow(() -> new NoSuchMethodError(start));
    }

    private interface Call<T> {
        Object start(Continuation<? super T> k) throws Throwable;
    }

    /** Nothing more: empty. */
    private static byte[] read(RecvStream in) throws IOException {
        return Tunnel.<byte[]>run(k -> {
            try {
                return READ.invoke(in, PIECE, k);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }

    @SuppressWarnings("unchecked")
    private static <T> T run(Call<T> call) throws IOException {
        try {
            return (T) BuildersKt.runBlocking(EmptyCoroutineContext.INSTANCE, (scope, k) -> {
                try {
                    return call.start((Continuation<? super T>) (Continuation<?>) k);
                } catch (Throwable e) {
                    throw Tunnel.<RuntimeException>unchecked(e);
                }
            });
        } catch (Throwable e) {
            if (e instanceof Error error) {
                throw error;
            }
            throw new IOException(e.toString(), e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <X extends Throwable> X unchecked(Throwable e) throws X {
        throw (X) e;
    }
}
