package com.github.ozanaaslan.ts3jbridge.shadow;

import com.github.ozanaaslan.ts3jbridge.direct.Tunnel;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/** The ways to servers with a tunnel, one for each while a tab needs it. All other servers are reached as usual. */
final class Tunnels {

    static final String PROTOCOL = "ts3jbridge/shadow/1"; // the same in the server

    interface Opener {
        Tunnel open(byte[] id) throws IOException;
    }

    private static final class Way {
        private Tunnel tunnel;
        private int tabs;
    }

    static volatile Opener opener = id -> Tunnel.open(PROTOCOL, id);
    private static final Map<String, Way> WAYS = new HashMap<>();

    private Tunnels() {}

    /** Where to connect for this address: itself, or the end of its tunnel on this computer. May take a moment. */
    static Address way(Address to) throws IOException {
        if (to.tunnel() == null) {
            return to;
        }
        synchronized (WAYS) {
            Way w = WAYS.get(to.host());
            if (w == null) {
                throw new IOException("The tab is closed.");
            }
            if (w.tunnel == null) {
                try {
                    w.tunnel = opener.open(to.tunnel());
                } catch (LinkageError e) {
                    throw new IOException("Tunnels do not work on this computer: " + e.getMessage(), e);
                }
            }
            return new Address("127.0.0.1", w.tunnel.port());
        }
    }

    /** A tab begins to use this address. */
    static void hold(Address a) {
        if (a.tunnel() != null) {
            synchronized (WAYS) {
                WAYS.computeIfAbsent(a.host(), h -> new Way()).tabs++;
            }
        }
    }

    /** It does not any more; the last goodbye may still need the way. */
    static void release(Address a) {
        if (a.tunnel() == null) {
            return;
        }
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                // then now
            }
            Tunnel over = null;
            synchronized (WAYS) {
                Way w = WAYS.get(a.host());
                if (w != null && --w.tabs == 0) {
                    WAYS.remove(a.host());
                    over = w.tunnel;
                }
            }
            if (over != null) {
                over.close();
            }
        }, "shadow-tunnel-end");
        t.setDaemon(true);
        t.start();
    }
}
