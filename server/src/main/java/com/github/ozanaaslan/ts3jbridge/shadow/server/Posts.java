package com.github.ozanaaslan.ts3jbridge.shadow.server;

import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

/**
 * What was written in the text channels, until somebody clears it. One thread does everything in order, so whoever asks also
 * gets what was written just before. Whoever runs the server can read it.
 */
@Component
class Posts {

    static final int PAGE = 50;
    private static final Logger LOG = LoggerFactory.getLogger("shadow");

    private final Tables.Posts table;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "shadow-posts");
        t.setDaemon(true);
        return t;
    });

    Posts(Tables.Posts table) {
        this.table = table;
    }

    /** The highest number so far, or 0. */
    long newest() {
        Long n = table.newest();
        return n == null ? 0 : n;
    }

    private void later(Runnable what, Runnable failed) {
        worker.execute(() -> {
            try {
                what.run();
            } catch (RuntimeException e) {
                LOG.error("The log of a text channel: {}", e.toString());
                failed.run();
            }
        });
    }

    void add(State.Post p, Runnable failed) {
        later(() -> table.save(p), failed);
    }

    /**
     * @param before a number, or 0 for the newest
     * @param found  gets up to {@link #PAGE} of them and one more if there are more, the newest first; on the thread of this
     */
    void read(int channel, long before, Consumer<List<State.Post>> found, Runnable failed) {
        later(() -> found.accept(table.findByChannelAndIdLessThanOrderByIdDesc(channel, before <= 0 ? Long.MAX_VALUE : before, PageRequest.of(0, PAGE + 1))), failed);
    }

    void clear(int channel, Runnable done, Runnable failed) {
        later(() -> {
            table.clear(channel);
            done.run();
        }, failed);
    }

    @PreDestroy
    void stop() {
        worker.shutdown();
        try {
            if (!worker.awaitTermination(10, TimeUnit.SECONDS)) {
                LOG.warn("Not everything from the text channels was written");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
