package com.github.ozanaaslan.ts3jbridge.shadow.server;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

/** What happens on the server, for bots: one line of JSON each, over a connection that stays open. */
@Component
class Streams implements Hub.Ear {

    private static final int WAITING = 1000;
    private static final int OF_ONE = 5;
    /** What somebody needs besides bot.listen. */
    private static final Map<String, String> MORE = Map.of("chat", "bot.read", "report", "member.reports", "warning", "member.warn");

    private record Stream(String member, BooleanSupplier valid, SseEmitter out, LinkedBlockingQueue<Map<String, Object>> queue) {}

    private final Hub hub;
    private final JsonMapper json = JsonMapper.builder().build();
    private final Set<Stream> all = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    Streams(Hub hub) {
        this.hub = hub;
        hub.listen(this);
    }

    @Override
    public void heard(Map<String, Object> what) {
        if (what.get("event").equals("rules")) {
            return;
        }
        for (Stream s : all) {
            if (what.get("event").equals("bot")) {
                s.queue.add(Map.of()); // looks whether its token is still good
            } else if (s.queue.size() > WAITING) {
                all.remove(s); // too slow; it can come again
            } else {
                s.queue.add(what);
            }
        }
    }

    /**
     * @param valid whether the token or the session is still good
     * @return null if this one has too many already
     */
    SseEmitter open(String member, BooleanSupplier valid) {
        if (closed || all.stream().filter(s -> s.member.equals(member)).count() >= OF_ONE) {
            return null;
        }
        Stream s = new Stream(member, valid, new SseEmitter(0L), new LinkedBlockingQueue<>());
        s.out.onCompletion(() -> all.remove(s));
        s.out.onError(e -> all.remove(s));
        all.add(s);
        Thread.ofVirtual().name("shadow-stream").start(() -> write(s));
        return s.out;
    }

    private void write(Stream s) {
        try {
            s.out.send(SseEmitter.event().comment("connected"));
            while (all.contains(s) && s.valid.getAsBoolean() && hub.may(s.member, "bot.listen")) {
                Map<String, Object> what = s.queue.poll(15, TimeUnit.SECONDS);
                if (what == null) {
                    s.out.send(SseEmitter.event().comment("still here"));
                } else if (!what.isEmpty() && (!MORE.containsKey((String) what.get("event")) || hub.may(s.member, MORE.get((String) what.get("event"))))) {
                    s.out.send(SseEmitter.event().name((String) what.get("event")).data(json.writeValueAsString(what), MediaType.TEXT_PLAIN));
                }
            }
            s.out.complete();
        } catch (IOException | IllegalStateException e) {
            // the bot is gone
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            all.remove(s);
        }
    }

    /** Before the web server waits for its last requests. */
    @EventListener(ContextClosedEvent.class)
    void stop() {
        closed = true;
        hub.unlisten(this);
        all.forEach(s -> s.queue.add(Map.of())); // wakes them up
        all.clear();
    }
}
