package com.github.ozanaaslan.ts3jbridge.shadow;

import java.net.URI;
import java.util.Locale;

/** Where a server is: a name or an IP address, with or without a port, or the ID of its tunnel as in "abc....iroh". */
record Address(String host, int port) {

    static final int USUAL = 9797;
    private static final String TUNNEL = ".iroh";
    private static final String LETTERS = "abcdefghijklmnopqrstuvwxyz234567";

    /** @throws IllegalArgumentException with a text for the user */
    static Address of(String written) {
        String text = written.strip().replaceFirst("(?i)^shadow://", "").replaceFirst("[/?#].*$", "").toLowerCase(Locale.ROOT);
        try {
            if (text.replaceFirst(":\\d*$", "").endsWith(TUNNEL)) {
                Address a = new Address(text.replaceFirst(":\\d*$", ""), USUAL);
                if (a.tunnel() == null) {
                    throw new IllegalArgumentException("This link of a tunnel is not complete. It has 52 letters and digits before \".iroh\".");
                }
                return a;
            }
            if (text.chars().filter(c -> c == ':').count() > 1 && !text.startsWith("[")) {
                text = "[" + text + "]"; // IPv6
            }
            URI u = new URI("wss://" + text);
            if (u.getHost() != null && u.getUserInfo() == null && u.getPort() != 0 && u.getPort() <= 65535) {
                return new Address(u.getHost(), u.getPort() < 0 ? USUAL : u.getPort());
            }
        } catch (java.net.URISyntaxException e) {
            // below
        }
        throw new IllegalArgumentException("This is no address of a server. It looks like shadow://voice.example.com");
    }

    /** The 32 bytes of the ID, or null if this is a usual address. */
    byte[] tunnel() {
        if (!host.matches("[a-z2-7]{52}\\.iroh")) {
            return null;
        }
        byte[] id = new byte[32];
        int bits = 0;
        int have = 0;
        for (int i = 0, at = 0; at < id.length; i++) {
            bits = bits << 5 | LETTERS.indexOf(host.charAt(i));
            have += 5;
            if (have >= 8) {
                have -= 8;
                id[at++] = (byte) (bits >> have);
                bits &= (1 << have) - 1;
            }
        }
        return id;
    }

    /** For a title. */
    String brief() {
        return tunnel() == null ? host : host.substring(0, 6) + "..." + TUNNEL;
    }

    URI uri() {
        return URI.create("wss://" + this + "/shadow");
    }

    /** As it is sent in the Host header. */
    @Override
    public String toString() {
        return port == 443 || host.endsWith(TUNNEL) ? host : host + ":" + port;
    }
}
