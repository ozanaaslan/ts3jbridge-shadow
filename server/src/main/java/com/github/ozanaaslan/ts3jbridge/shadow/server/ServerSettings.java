package com.github.ozanaaslan.ts3jbridge.shadow.server;

import java.nio.file.Path;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * What the operator sets, see application.yml.
 *
 * @param template what the server looks like at its first start, see {@link Template}; null for the usual groups and one channel
 * @param codec how people send their voice, opus or adpcm; the client does it, the server only says which
 * @param video the most kbit/s that one person can send for a video, 0 for no videos; each viewer needs as much again from the server
 * @param tunnel whether admins may open one, see {@link Tunnel}
 * @param connections how many may come from one address at the same time, 0 for any number; does not count in the own network
 */
@ConfigurationProperties("shadow")
public record ServerSettings(@DefaultValue("data") Path data, @DefaultValue("Shadow server") String name, @DefaultValue("64") int slots,
                             @DefaultValue("") String password, @DefaultValue("self") String tls, @DefaultValue("true") boolean udp,
                             @DefaultValue List<String> addresses, @DefaultValue("90") int log, @DefaultValue("10000") int video, @DefaultValue Files files, @DefaultValue Sounds sounds, Path template,
                             @DefaultValue("opus") String codec, @DefaultValue("10") int connections, @DefaultValue("true") boolean tunnel) {

    static final List<String> CODECS = List.of("opus", "adpcm");

    public ServerSettings {
        if (!CODECS.contains(codec)) {
            throw new IllegalArgumentException("shadow.codec is opus or adpcm, not " + codec);
        }
        template = template == null || template.toString().isBlank() ? null : template; // an empty setting is none
    }

    /**
     * The soundboard of the server.
     *
     * @param most    sounds, 0 for none
     * @param seconds of one of them, up to 40
     */
    public record Sounds(@DefaultValue("50") int most, @DefaultValue("30") int seconds) {}

    /**
     * Files in the chat.
     *
     * @param largest in MB, 0 for no files at all
     * @param hours until they are deleted
     * @param space in MB, for all together
     */
    public record Files(@DefaultValue("25") int largest, @DefaultValue("24") int hours, @DefaultValue("1024") int space) {}
}
