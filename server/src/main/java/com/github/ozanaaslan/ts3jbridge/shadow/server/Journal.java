package com.github.ozanaaslan.ts3jbridge.shadow.server;

import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * What happened, with reports and warnings, and numbers over time. Nothing people say or write to each other is in it, and
 * no IP addresses. Only written here, on a thread of its own; it is read straight from the database.
 */
@Component
class Journal {

    private static final Logger LOG = LoggerFactory.getLogger("shadow");

    private final Tables.Entries entries;
    private final Tables.Metrics metrics;
    private final int days;
    private final ExecutorService writer = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "shadow-log");
        t.setDaemon(true);
        return t;
    });

    Journal(Tables.Entries entries, Tables.Metrics metrics, ServerSettings settings) {
        this.entries = entries;
        this.metrics = metrics;
        days = settings.log();
    }

    private void later(Runnable what) {
        writer.execute(() -> {
            try {
                what.run();
            } catch (RuntimeException e) {
                LOG.warn("The log could not be written: {}", e.toString());
            }
        });
    }

    /** @param by who did it, or null for the server; @param to whom it was about, or null */
    void add(String kind, State.Member by, State.Member to, String text) {
        State.Entry e = new State.Entry();
        e.time = System.currentTimeMillis();
        e.kind = kind;
        e.actor = by == null ? "" : by.id;
        e.actorName = by == null ? "" : by.name;
        e.target = to == null ? "" : to.id;
        e.targetName = to == null ? "" : to.name;
        e.text = text.length() > 500 ? text.substring(0, 500) : text;
        e.pending = kind.equals("report");
        later(() -> entries.save(e));
    }

    void metric(State.Metric m) {
        later(() -> metrics.save(m));
    }

    /** Takes away what is too old; reports and warnings stay. */
    void sweep() {
        if (days > 0) {
            long before = System.currentTimeMillis() - Duration.ofDays(days).toMillis();
            later(() -> entries.sweep(before));
        }
    }

    /** Waits until everything is written. */
    void flush() {
        try {
            writer.submit(() -> { }).get(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            LOG.warn("The log is behind");
        }
    }

    @PreDestroy
    void stop() {
        writer.shutdown();
        try {
            writer.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
