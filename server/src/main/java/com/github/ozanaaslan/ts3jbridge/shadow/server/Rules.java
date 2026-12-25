package com.github.ozanaaslan.ts3jbridge.shadow.server;

import jakarta.annotation.PreDestroy;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Automations: when something happens, or at a certain time, do this. Made of blocks or as a script ({@link Script}).
 * Each may do what its author may do at that moment. What an automation does never starts another one.
 */
@Component
class Rules implements Hub.Ear {

    private static final Logger LOG = LoggerFactory.getLogger("shadow");
    private static final int STEPS = 1000;
    private static final int AT_ONCE = 20;    // runs of one rule
    private static final int IN_TEN = 30;     // new runs of one rule in ten seconds
    private static final long LONGEST = 3600; // seconds of waiting in one run
    private static final Pattern PLACE = Pattern.compile("\\{([A-Za-z_][A-Za-z0-9_]{0,40})}");

    /** Why a run ended early. The text is for the author. */
    static final class Failed extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Failed(String why) {
            super(why, null, false, false);
        }
    }

    static final class Stop extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Stop() {
            super("", null, false, false);
        }
    }

    /** One rule, with what it did since the start of the server. */
    private static final class Active {
        private volatile Hub.Rule rule;
        private volatile JsonNode body;
        private final Map<String, String> memory = new ConcurrentHashMap<>();
        private final Deque<Long> starts = new ArrayDeque<>();
        private final java.util.concurrent.locks.ReentrantLock turn = new java.util.concurrent.locks.ReentrantLock(true); // one after the other, except while they wait
        private int running;
        private long runs;
        private long last;
        private String problem = "";
        private final Deque<String> said = new ArrayDeque<>();
    }

    private final Hub hub;
    private final JsonMapper json = JsonMapper.builder().build();
    private final Map<Integer, Active> all = new ConcurrentHashMap<>();
    private final ScheduledExecutorService clock = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "shadow-rules");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean closed;
    private long minute = System.currentTimeMillis() / 60_000;

    Rules(Hub hub) {
        this.hub = hub;
        load();
        hub.listen(this);
        clock.scheduleWithFixedDelay(this::tick, 1, 1, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        closed = true;
        hub.unlisten(this);
        clock.shutdownNow();
    }

    private void load() {
        List<Hub.Rule> now = hub.rules();
        all.keySet().retainAll(now.stream().map(Hub.Rule::id).toList());
        for (Hub.Rule r : now) {
            Active a = all.computeIfAbsent(r.id(), k -> {
                Active x = new Active();
                json.readTree(r.memory()).properties().forEach(e -> x.memory.put(e.getKey(), e.getValue().asString("")));
                return x;
            });
            a.rule = r;
            a.body = json.readTree(r.body());
        }
    }

    List<Map<String, Object>> list() {
        return hub.rules().stream().map(r -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.id());
            m.put("name", r.name());
            m.put("author", r.author());
            m.put("authorName", r.authorName());
            m.put("on", r.on());
            m.put("body", json.readTree(r.body()));
            Active a = all.get(r.id());
            if (a != null) {
                synchronized (a) {
                    m.put("runs", a.runs);
                    m.put("last", a.last);
                    m.put("problem", a.problem);
                    m.put("said", List.copyOf(a.said));
                }
                m.put("memory", new java.util.TreeMap<>(a.memory));
            }
            return m;
        }).toList();
    }

    // ---- when

    @Override
    public void heard(Map<String, Object> what) {
        if (closed) {
            return;
        }
        if (what.get("event").equals("rules")) {
            clock.execute(this::load);
        } else if (!Boolean.TRUE.equals(what.get("automatic"))) {
            clock.execute(() -> happened(what));
        }
    }

    private void happened(Map<String, Object> what) {
        for (Active a : all.values()) {
            JsonNode on = a.body.path("on");
            int channel = on.path("channel").asInt(0);
            int group = on.path("group").asInt(0);
            String starts = on.path("starts").asString("").strip().toLowerCase(Locale.ROOT);
            if (a.rule.on() && on.path("event").asString("").equals(what.get("event")) && (channel == 0 || Integer.valueOf(channel).equals(what.get("channel")))
                    && (group == 0 || Integer.valueOf(group).equals(what.get("group"))) && String.valueOf(what.getOrDefault("text", "")).toLowerCase(Locale.ROOT).startsWith(starts)) {
                start(a, what);
            }
        }
    }

    private void tick() {
        try {
            long now = System.currentTimeMillis() / 60_000;
            while (minute < now) { // none is left out, but nothing old is done after the computer slept
                minute = Math.max(minute + 1, now - 2);
                LocalDateTime t = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(minute * 60_000), ZoneId.systemDefault());
                for (Active a : all.values()) {
                    if (a.rule.on() && a.body.path("on").path("event").asString("").equals("time") && due(a.body.path("on"), t)) {
                        start(a, Map.of("event", "time"));
                    }
                }
            }
        } catch (RuntimeException e) {
            LOG.error("The schedules failed", e);
        }
    }

    /** Every so many minutes, or at a time of the day, on all days or some of them (1: Monday). */
    static boolean due(JsonNode on, LocalDateTime t) {
        JsonNode days = on.path("days");
        if (days.isArray() && !days.isEmpty() && days.valueStream().noneMatch(d -> d.asInt(0) == t.getDayOfWeek().getValue())) {
            return false;
        }
        int every = on.path("every").asInt(0);
        return every > 0 ? (t.getHour() * 60 + t.getMinute()) % every == 0 : on.path("at").asString("").equals(t.format(DateTimeFormatter.ofPattern("HH:mm")));
    }

    /** @return false if somebody else wrote it */
    boolean runNow(int id, String member) {
        Active a = all.get(id);
        if (a == null || !a.rule.author().equals(member)) {
            return false;
        }
        Map<String, Object> what = new LinkedHashMap<>(hub.facts(member));
        what.put("event", "test");
        what.put("text", "");
        what.put("by", hub.name(member));
        start(a, what);
        return true;
    }

    private void start(Active a, Map<String, Object> what) {
        synchronized (a) {
            long now = System.currentTimeMillis();
            while (!a.starts.isEmpty() && now - a.starts.peek() > 10_000) {
                a.starts.poll();
            }
            if (a.running >= AT_ONCE || a.starts.size() >= IN_TEN) {
                a.problem = "It ran too often, so some runs were left out.";
                return;
            }
            a.starts.add(now);
            a.running++;
            a.runs++;
            a.last = now;
            a.problem = "";
        }
        Thread.ofVirtual().name("shadow-rule").start(() -> {
            String problem = "";
            a.turn.lock();
            String before = json.writeValueAsString(new java.util.TreeMap<>(a.memory));
            try {
                if (!hub.may(a.rule.author(), a.body.has("code") ? "rules.script" : "rules.edit")) {
                    throw new Failed("Its author may not make automations any more.");
                }
                Run run = new Run(a, new LinkedHashMap<>(what));
                if (a.body.has("code")) {
                    Script.run(a.body.path("code").asString(""), run);
                } else {
                    run.steps(a.body.path("steps"));
                }
            } catch (Stop e) {
                // as it says
            } catch (Failed e) {
                problem = e.getMessage();
            } catch (RuntimeException | StackOverflowError e) {
                LOG.debug("An automation failed", e);
                problem = "It failed: " + e.getMessage();
            }
            synchronized (a) {
                a.running--;
                a.problem = problem.isEmpty() ? a.problem : problem;
            }
            String after = json.writeValueAsString(new java.util.TreeMap<>(a.memory));
            if (!after.equals(before)) {
                hub.remember(a.rule.id(), after);
            }
            a.turn.unlock();
        });
    }

    // ---- what

    /** One time that a rule does its work. */
    final class Run {
        private final Active a;
        private Map<String, Object> facts;
        private int steps;
        private long waited;

        private Run(Active a, Map<String, Object> facts) {
            this.a = a;
            this.facts = facts;
        }

        Map<String, Object> facts() {
            return facts;
        }

        Map<String, String> memory() {
            return a.memory;
        }

        List<Map<String, Object>> people() {
            return hub.people();
        }

        String look() {
            return hub.look(a.rule.author());
        }

        void say(String text) {
            synchronized (a) {
                a.said.addFirst(LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")) + "  " + (text.length() > 300 ? text.substring(0, 300) : text));
                if (a.said.size() > 30) {
                    a.said.removeLast();
                }
            }
        }

        void remember(String name, String value) {
            if (value.length() > 2000 || a.memory.size() >= 100 && !a.memory.containsKey(name)) {
                throw new Failed("It wants to remember too much.");
            }
            a.memory.put(name, value);
        }

        /** Counts, so that nothing goes on for ever. */
        void step() {
            if (++steps > STEPS) {
                throw new Failed("It did more than " + STEPS + " steps in one run.");
            }
            if (closed || !all.containsKey(a.rule.id())) {
                throw new Stop();
            }
        }

        void pause(double seconds) {
            long ms = (long) (Math.clamp(Double.isNaN(seconds) ? 0 : seconds, 0, LONGEST) * 1000);
            waited += ms;
            if (waited > LONGEST * 1000) {
                throw new Failed("It waited longer than an hour in one run.");
            }
            a.turn.unlock();
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                throw new Stop();
            } finally {
                a.turn.lock();
            }
            Map<String, Object> now = hub.facts(String.valueOf(facts.getOrDefault("member", ""))); // the person may be somewhere else
            facts.putAll(now);
        }

        List<JsonNode> act(JsonNode message) {
            step();
            List<JsonNode> said = hub.as(a.rule.author(), a.rule.name(), true, message);
            for (JsonNode s : said) {
                if (s.path("t").asString("").equals("event") && s.path("tone").asString("").equals("bad")) {
                    throw new Failed(s.path("text").asString(""));
                }
            }
            return said;
        }

        private int who() {
            int who = facts.get("who") instanceof Number n ? n.intValue() : 0;
            if (who == 0) {
                throw new Failed("There is nobody this is about, or they left. A \"for each person\" block chooses people.");
            }
            return who;
        }

        /** Puts in what is meant by {name} and the like. */
        String fill(String text) {
            Matcher m = PLACE.matcher(text);
            return m.replaceAll(x -> Matcher.quoteReplacement(value(x.group(1))));
        }

        private String value(String name) {
            LocalDateTime now = LocalDateTime.now();
            return switch (name) {
                case "channel" -> String.valueOf(facts.getOrDefault("channelName", ""));
                case "group" -> String.valueOf(facts.getOrDefault("groupName", ""));
                case "people" -> String.valueOf(hub.people().size());
                case "time" -> now.format(DateTimeFormatter.ofPattern("HH:mm"));
                case "date" -> now.format(DateTimeFormatter.ISO_LOCAL_DATE);
                case "weekday" -> now.getDayOfWeek().getDisplayName(java.time.format.TextStyle.FULL, Locale.ENGLISH);
                case "random" -> String.valueOf(1 + (int) (Math.random() * 100));
                case "name", "text", "by", "visits", "idle", "online", "rank", "muted", "away" -> String.valueOf(facts.getOrDefault(name, ""));
                default -> a.memory.getOrDefault(name, "");
            };
        }

        private void steps(JsonNode list) {
            for (JsonNode s : list) {
                step();
                String text = fill(s.path("text").asString(""));
                ObjectNode m = json.createObjectNode();
                switch (s.path("do").asString("")) {
                    case "say" -> {
                        String to = s.path("to").asString("channel");
                        m.put("t", "say").put("to", to).put("text", text);
                        if (to.equals("channel")) {
                            int c = s.path("channel").asInt(0);
                            m.put("channel", c != 0 ? c : facts.get("channel") instanceof Number n ? n.intValue() : 0);
                        } else if (to.equals("person")) {
                            m.put("who", who());
                        }
                        act(m);
                    }
                    case "sound" -> {
                        int c = s.path("channel").asInt(0);
                        act(m.put("t", "sound").put("id", s.path("sound").asString("")).put("channel", c != 0 ? c : facts.get("channel") instanceof Number n ? n.intValue() : 0));
                    }
                    case "poke" -> act(m.put("t", "poke").put("who", who()).put("text", text));
                    case "warn" -> act(m.put("t", "warn").put("who", who()).put("text", text));
                    case "move" -> act(m.put("t", "move").put("who", who()).put("channel", s.path("channel").asInt(0)));
                    case "kick" -> act(m.put("t", "kick").put("who", who()).put("reason", text));
                    case "kickChannel" -> act(m.put("t", "channelKick").put("who", who()).put("reason", text));
                    case "ban" -> act(m.put("t", "ban").put("who", who()).put("reason", text).put("minutes", Math.max(1, s.path("minutes").asInt(60))));
                    case "talk" -> act(m.put("t", "talk").put("who", who()).put("on", s.path("on").asBoolean(true)));
                    case "group" -> act(m.put("t", "group").put("who", who()).put("group", s.path("group").asInt(0)).put("on", s.path("on").asBoolean(true)).put("minutes", s.path("minutes").asInt(0)));
                    case "room" -> act(m.put("t", "channel").put("name", text).put("parent", s.path("channel").asInt(0)).put("temporary", true).put("with", who()));
                    case "edit" -> {
                        String field = s.path("field").asString("topic");
                        act(m.put("t", "channel").put("channel", s.path("channel").asInt(0)).put(field.equals("name") || field.equals("description") ? field : "topic", text));
                    }
                    case "log" -> say(text);
                    case "wait" -> pause(number(fill(s.path("seconds").asString("0"))));
                    case "set" -> remember(name(s), text);
                    case "add" -> {
                        double sum = number(a.memory.getOrDefault(name(s), "0")) + number(text);
                        remember(name(s), sum == Math.rint(sum) && Math.abs(sum) < 1e15 ? String.valueOf((long) sum) : String.valueOf(sum));
                    }
                    case "if" -> steps(s.path(is(s) ? "then" : "else"));
                    case "repeat" -> {
                        int times = Math.clamp((int) number(fill(s.path("times").asString("1"))), 0, STEPS);
                        for (int i = 0; i < times; i++) {
                            steps(s.path("steps"));
                        }
                    }
                    case "each" -> {
                        Map<String, Object> old = facts;
                        for (Map<String, Object> p : hub.people()) {
                            facts = new LinkedHashMap<>(old);
                            facts.putAll(p);
                            steps(s.path("steps"));
                        }
                        facts = old;
                    }
                    case "stop" -> throw new Stop();
                    default -> throw new Failed("There is a block that this server does not know.");
                }
            }
        }

        private String name(JsonNode s) {
            String name = s.path("name").asString("");
            if (!name.matches("[A-Za-z_][A-Za-z0-9_]{0,40}")) {
                throw new Failed("The name of something to remember is made of letters, numbers and _.");
            }
            return name;
        }

        private boolean is(JsonNode s) {
            String left = fill(s.path("a").asString("")).strip();
            String right = fill(s.path("b").asString("")).strip();
            boolean numbers = isNumber(left) && isNumber(right);
            return switch (s.path("is").asString("=")) {
                case "=" -> numbers ? number(left) == number(right) : left.equalsIgnoreCase(right);
                case "!=" -> numbers ? number(left) != number(right) : !left.equalsIgnoreCase(right);
                case "<" -> number(left) < number(right);
                case ">" -> number(left) > number(right);
                case "contains" -> left.toLowerCase(Locale.ROOT).contains(right.toLowerCase(Locale.ROOT));
                case "starts" -> left.toLowerCase(Locale.ROOT).startsWith(right.toLowerCase(Locale.ROOT));
                case "group" -> facts.get("groups") instanceof List<?> g && g.contains(s.path("group").asInt(0));
                case "!group" -> !(facts.get("groups") instanceof List<?> g && g.contains(s.path("group").asInt(0)));
                case "channel" -> Integer.valueOf(s.path("channel").asInt(0)).equals(facts.get("channel"));
                case "!channel" -> !Integer.valueOf(s.path("channel").asInt(0)).equals(facts.get("channel"));
                default -> throw new Failed("There is a condition that this server does not know.");
            };
        }
    }

    private static boolean isNumber(String s) {
        return s.matches("-?\\d{1,15}(\\.\\d{1,10})?");
    }

    static double number(String s) {
        String t = s.strip().replace(',', '.');
        if (t.isEmpty()) {
            return 0;
        }
        if (!isNumber(t)) {
            throw new Failed("\"" + (t.length() > 40 ? t.substring(0, 40) : t) + "\" is no number.");
        }
        return Double.parseDouble(t);
    }
}
