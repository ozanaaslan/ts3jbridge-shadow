package com.github.ozanaaslan.ts3jbridge.shadow;

import java.net.URI;
import java.util.Locale;

/** Where a server is: a name or an IP address, with or without a port. */
record Address(String host, int port) {

    static final int USUAL = 9797;

    /** @throws IllegalArgumentException with a text for the user */
    static Address of(String written) {
        String text = written.strip().replaceFirst("(?i)^shadow://", "").replaceFirst("[/?#].*$", "").toLowerCase(Locale.ROOT);
        try {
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

    URI uri() {
        return URI.create("wss://" + this + "/shadow");
    }

    /** As it is sent in the Host header. */
    @Override
    public String toString() {
        return port == 443 ? host : host + ":" + port;
    }
}
