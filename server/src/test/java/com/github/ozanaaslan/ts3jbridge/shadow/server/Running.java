package com.github.ozanaaslan.ts3jbridge.shadow.server;

import java.nio.file.Path;
import org.springframework.context.ConfigurableApplicationContext;

/** The real server, for the tests of the client. */
public final class Running implements AutoCloseable {

    public final int port;
    private final ConfigurableApplicationContext context;

    public Running(Path data, int port, String... more) {
        String[] args = new String[more.length + 3];
        args[0] = "--server.port=" + port;
        args[1] = "--server.address=127.0.0.1";
        args[2] = "--shadow.data=" + data;
        System.arraycopy(more, 0, args, 3, more.length);
        context = ShadowServer.start(args);
        this.port = context.getEnvironment().getProperty("local.server.port", Integer.class, port);
    }

    /** As if somebody had written all this, faster than the server lets them: "line 1." and so on. */
    public void write(int channel, String member, String name, int count) {
        Posts posts = context.getBean(Posts.class);
        long from = posts.newest();
        for (int i = 1; i <= count; i++) {
            State.Post p = new State.Post();
            p.id = from + i;
            p.time = System.currentTimeMillis();
            p.channel = channel;
            p.member = member;
            p.name = name;
            p.text = "line " + i + ".";
            posts.add(p, () -> { });
        }
    }

    @Override
    public void close() {
        context.close();
    }
}
