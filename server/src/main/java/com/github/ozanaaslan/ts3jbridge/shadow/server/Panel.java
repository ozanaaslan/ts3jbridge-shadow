package com.github.ozanaaslan.ts3jbridge.shadow.server;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The web panel. There are no passwords: whoever opens it has to be on the server, from the same IP address and with the
 * right web.login, and gets a code there that works once. Everything it does goes through {@link Hub#as}, with the
 * rights this person has at that moment.
 */
@RestController
@RequestMapping("/api")
class Panel {

    static final String SESSION = "shadow-session";
    static final String ATTEMPT = "shadow-login";
    private static final long CODE = Duration.ofMinutes(5).toMillis();
    private static final long LONGEST = Duration.ofHours(12).toMillis();
    private static final long IDLE = Duration.ofHours(1).toMillis();
    private static final int TRIES = 5;
    private static final String LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"; // 32, without those that look alike

    private record Session(String member, String network, long since, AtomicInteger acts, java.util.concurrent.atomic.AtomicLong used) {}

    /** @param codes whose code it is */
    private record Attempt(Map<String, String> codes, String network, long until, AtomicInteger tries) {}

    /** What goes wrong, with the number for the browser. */
    private static final class Problem extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final int status;

        Problem(int status, String text) {
            super(text, null, false, false);
            this.status = status;
        }
    }

    private final Hub hub;
    private final Rules rules;
    private final Streams streams;
    private final Tables.Entries entries;
    private final Tables.Metrics metrics;
    private final JsonMapper json = JsonMapper.builder().build();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>(); // by the hash of the word in the cookie
    private final Map<String, Attempt> attempts = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> asked = new ConcurrentHashMap<>(); // how often a network wanted a code
    private final Map<String, long[]> fast = new ConcurrentHashMap<>(); // requests of a bot in this second
    private long stretch;

    Panel(Hub hub, Rules rules, Streams streams, Tables.Entries entries, Tables.Metrics metrics) {
        this.hub = hub;
        this.rules = rules;
        this.streams = streams;
        this.entries = entries;
        this.metrics = metrics;
    }

    // ---- who it is

    /** The address, or for IPv6 the network at home: a computer has several addresses in it. */
    static String network(String ip) {
        if (ip.equals(Tunnel.FROM)) {
            return Tunnel.FROM;
        }
        try {
            InetAddress a = InetAddress.getByName(ip.replaceAll("%.*", "")); // only numbers come here, so nobody is asked
            if (a.isLoopbackAddress()) {
                return "this computer";
            }
            byte[] b = a.getAddress();
            return Arrays.toString(a instanceof Inet6Address ? Arrays.copyOf(b, 8) : b);
        } catch (UnknownHostException e) {
            return "?" + ip;
        }
    }

    /** This computer or one beside it, such as a proxy or Docker, or the tunnel, behind which are many people. */
    static boolean near(String ip) {
        if (ip.equals(Tunnel.FROM)) {
            return true;
        }
        try {
            InetAddress a = InetAddress.getByName(ip.replaceAll("%.*", ""));
            return a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress() || a instanceof Inet6Address && (a.getAddress()[0] & 0xfe) == 0xfc;
        } catch (UnknownHostException e) {
            return false;
        }
    }

    private static String word(HttpServletRequest r, String name) {
        Cookie[] all = r.getCookies();
        return all == null ? "" : Arrays.stream(all).filter(c -> c.getName().equals(name)).map(Cookie::getValue).findFirst().orElse("");
    }

    private static String cookie(HttpServletRequest r, String name, String word, long milliseconds) {
        return ResponseCookie.from(name, word).httpOnly(true).secure(r.isSecure()).sameSite("Strict").path("/").maxAge(Duration.ofMillis(milliseconds)).build().toString();
    }

    /** Other pages cannot send this header, so nothing is done for them. */
    private static void own(HttpServletRequest r) {
        if (!"1".equals(r.getHeader("X-Shadow"))) {
            throw new Problem(403, "This did not come from the panel.");
        }
    }

    private Session session(HttpServletRequest r) {
        String word = word(r, SESSION);
        Session s = word.isEmpty() ? null : sessions.get(Secrets.hash(word));
        long now = System.currentTimeMillis();
        if (s == null || now - s.since > LONGEST || now - s.used.get() > IDLE || !s.network.equals(network(r.getRemoteAddr())) || !hub.may(s.member, "web.login")) {
            if (s != null) {
                sessions.remove(Secrets.hash(word));
            }
            throw new Problem(401, "Log in first.");
        }
        return s;
    }

    /** @param acts whether the user did something, not only the page */
    private String member(HttpServletRequest r, boolean acts, String... oneOf) {
        String header = r.getHeader(HttpHeaders.AUTHORIZATION);
        String member;
        if (header != null) {
            member = bot(header);
        } else {
            Session s = session(r);
            if (acts) {
                own(r);
                s.used.set(System.currentTimeMillis());
            }
            member = s.member;
        }
        if (oneOf.length > 0 && Arrays.stream(oneOf).noneMatch(n -> hub.may(member, n))) {
            throw new Problem(403, "You do not have the right to see this (" + oneOf[0] + ").");
        }
        return member;
    }

    /** Bots have a token instead of a cookie: "Authorization: Bearer shadow_...". Thirty requests in a second are enough. */
    private String bot(String header) {
        String member = header.startsWith("Bearer ") ? hub.bot(header.substring(7).strip()) : null;
        if (member == null) {
            throw new Problem(401, "This token is wrong.");
        }
        long second = System.nanoTime() / 1_000_000_000L;
        long[] count = fast.merge(member, new long[] {second, 1}, (a, b) -> a[0] == b[0] ? new long[] {a[0], a[1] + 1} : b);
        if (count[1] > 30) {
            throw new Problem(429, "Too many requests. Thirty in a second are possible.");
        }
        return member;
    }

    /** What happens, as it happens (server-sent events). */
    @GetMapping("/events")
    org.springframework.web.servlet.mvc.method.annotation.SseEmitter events(HttpServletRequest r) {
        String member = member(r, false, "bot.listen");
        String header = r.getHeader(HttpHeaders.AUTHORIZATION);
        Session s = header == null ? session(r) : null;
        var out = streams.open(member, header == null ? () -> sessions.containsValue(s) : () -> member.equals(hub.bot(header.substring(7).strip())));
        if (out == null) {
            throw new Problem(429, "There are too many of these connections already.");
        }
        return out;
    }

    private synchronized void sweep() {
        long now = System.currentTimeMillis();
        if (now - stretch > 600_000) {
            stretch = now;
            asked.clear();
        }
        attempts.values().removeIf(a -> a.until < now);
        sessions.values().removeIf(s -> now - s.since > LONGEST || now - s.used.get() > IDLE);
    }

    private static String code() {
        StringBuilder s = new StringBuilder();
        for (byte b : Secrets.random(8)) {
            s.append(s.length() == 4 ? "-" : "").append(LETTERS.charAt(b & 31));
        }
        return s.toString();
    }

    /** The answer is always the same, so nobody learns who is here. */
    @PostMapping("/login")
    ResponseEntity<Map<String, Object>> login(HttpServletRequest r) {
        own(r);
        sweep();
        String network = network(r.getRemoteAddr());
        if (asked.size() > 10_000 || asked.computeIfAbsent(network, k -> new AtomicInteger()).incrementAndGet() > 6) {
            throw new Problem(429, "Too many codes were asked for. Try again in ten minutes.");
        }
        attempts.values().removeIf(a -> a.network.equals(network)); // only the last one counts
        String word = Secrets.text(Secrets.random(24));
        attempts.put(Secrets.hash(word), new Attempt(hub.invite(ip -> network(ip).equals(network), Panel::code), network, System.currentTimeMillis() + CODE, new AtomicInteger()));
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie(r, ATTEMPT, word, CODE)).body(Map.of("minutes", CODE / 60_000));
    }

    @PostMapping("/code")
    ResponseEntity<Map<String, Object>> code(HttpServletRequest r) throws IOException {
        own(r);
        String word = Secrets.hash(word(r, ATTEMPT));
        Attempt a = attempts.get(word);
        String network = network(r.getRemoteAddr());
        if (a == null || a.until < System.currentTimeMillis() || !a.network.equals(network)) {
            throw new Problem(410, "The code is too old. Get a new one.");
        }
        if (a.tries.incrementAndGet() > TRIES) {
            attempts.remove(word);
            throw new Problem(410, "That was wrong too often. Get a new code.");
        }
        String given = body(r).path("code").asString("").toUpperCase(java.util.Locale.ROOT).replaceAll("[^A-Z0-9]", "");
        String member = null;
        for (Map.Entry<String, String> e : a.codes.entrySet()) {
            member = Secrets.same(e.getKey().replace("-", ""), given) ? e.getValue() : member;
        }
        if (member == null) {
            throw new Problem(403, "This code is wrong.");
        }
        if (attempts.remove(word) == null) {
            throw new Problem(410, "The code was used already.");
        }
        String fresh = Secrets.text(Secrets.random(32));
        long now = System.currentTimeMillis();
        sessions.put(Secrets.hash(fresh), new Session(member, network, now, new AtomicInteger(), new java.util.concurrent.atomic.AtomicLong(now)));
        hub.note("web", member, null, "Logged in to the web panel");
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie(r, SESSION, fresh, LONGEST)).header(HttpHeaders.SET_COOKIE, cookie(r, ATTEMPT, "", 0)).body(Map.of("ok", true));
    }

    @PostMapping("/logout")
    ResponseEntity<Map<String, Object>> logout(HttpServletRequest r) {
        own(r);
        sessions.remove(Secrets.hash(word(r, SESSION)));
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie(r, SESSION, "", 0)).body(Map.of("ok", true));
    }

    @ExceptionHandler(Problem.class)
    ResponseEntity<Map<String, Object>> problem(Problem p) {
        return ResponseEntity.status(p.status).body(Map.of("problem", p.getMessage()));
    }

    private JsonNode body(HttpServletRequest r) throws IOException {
        byte[] all = r.getInputStream().readNBytes(100_001);
        if (all.length > 100_000) {
            throw new Problem(413, "This is too long.");
        }
        try {
            JsonNode m = json.readTree(all);
            if (m != null && m.isObject()) {
                return m;
            }
        } catch (tools.jackson.core.JacksonException e) {
            // see below
        }
        throw new Problem(400, "This was not understood.");
    }

    // ---- what it shows

    @GetMapping(path = "/state", produces = MediaType.APPLICATION_JSON_VALUE)
    String state(HttpServletRequest r) {
        String member = member(r, false);
        String more = json.writeValueAsString(Map.of("me", member, "myName", hub.name(member), "permissions", Permissions.KNOWN.entrySet().stream().map(e -> List.of(e.getKey(), e.getValue())).toList(),
                "openReports", hub.may(member, "member.reports") ? entries.countByPendingTrue() : 0));
        String all = hub.look(member);
        return more.substring(0, more.length() - 1) + "," + all.substring(1);
    }

    /** Does one thing; the answers are the messages somebody on the server would get. */
    @PostMapping("/act")
    Map<String, Object> act(HttpServletRequest r) throws IOException {
        String member = member(r, true);
        return Map.of("said", hub.as(member, null, false, body(r)));
    }

    @GetMapping("/log")
    Map<String, Object> log(HttpServletRequest r, @RequestParam(name = "kind", defaultValue = "") String kind, @RequestParam(name = "who", defaultValue = "") String who,
            @RequestParam(name = "open", defaultValue = "false") boolean open, @RequestParam(name = "page", defaultValue = "0") int page) {
        member(r, false, kind.equals("report") ? "member.reports" : kind.equals("warning") ? "member.warn" : "server.log", "server.log");
        List<State.Entry> all = entries.find(kind, who, open, PageRequest.of(Math.clamp(page, 0, 100_000), 51));
        return Map.of("entries", all.stream().limit(50).map(Panel::entry).toList(), "more", all.size() > 50);
    }

    private static Map<String, Object> entry(State.Entry e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", e.id);
        m.put("time", e.time);
        m.put("kind", e.kind);
        m.put("actor", e.actor);
        m.put("actorName", e.actorName);
        m.put("target", e.target);
        m.put("targetName", e.targetName);
        m.put("text", e.text);
        m.put("open", e.pending);
        return m;
    }

    @PostMapping("/reports/{id}")
    Map<String, Object> close(HttpServletRequest r, @PathVariable("id") long id) throws IOException {
        String member = member(r, true, "member.reports");
        boolean open = body(r).path("open").asBoolean(false);
        State.Entry e = entries.findById(id).filter(x -> x.kind.equals("report")).orElseThrow(() -> new Problem(404, "This report does not exist any more."));
        if (e.pending != open) {
            e.pending = open;
            entries.save(e);
            hub.note("closed", member, e.target, (open ? "Opened again: " : "Closed: ") + e.text);
        }
        return Map.of("ok", true);
    }

    @GetMapping("/people/{id}")
    Map<String, Object> person(HttpServletRequest r, @PathVariable("id") String id) {
        String member = member(r, false, "group.give", "group.edit", "member.warn", "member.ban", "member.reports", "web.stats");
        Map<String, Object> m = new LinkedHashMap<>(hub.person(member, id));
        if (m.isEmpty()) {
            throw new Problem(404, "This server does not know this person.");
        }
        m.put("warnings", entries.countByKindAndTarget("warning", id));
        m.put("reports", entries.countByKindAndTarget("report", id));
        return m;
    }

    /** The numbers, put together so that there are about fifty of each. */
    @GetMapping("/stats")
    Map<String, Object> stats(HttpServletRequest r, @RequestParam(name = "days", defaultValue = "7") int wanted) {
        member(r, false, "web.stats");
        int days = wanted <= 1 ? 1 : wanted <= 7 ? 7 : wanted <= 30 ? 30 : 90;
        long step = Duration.ofMinutes(days == 1 ? 30 : days == 7 ? 180 : days == 30 ? 720 : 1440).toMillis();
        long shift = java.time.ZoneId.systemDefault().getRules().getOffset(java.time.Instant.now()).getTotalSeconds() * 1000L; // so that a day begins at midnight
        long now = System.currentTimeMillis();
        long first = (now - Duration.ofDays(days).toMillis() + shift) / step * step - shift + step;
        int count = (int) ((now - first) / step) + 1;
        long[][] sums = new long[count][6];
        double[][] week = new double[7][24];
        int[][] seen = new int[7][24];
        List<State.Metric> all = new ArrayList<>(metrics.findByTimeGreaterThanEqualOrderByTime(Math.min(first, now - Duration.ofDays(28).toMillis())));
        all.add(hub.now());
        for (State.Metric m : all) {
            var when = java.time.Instant.ofEpochMilli(m.time).atZone(java.time.ZoneId.systemDefault());
            if (now - m.time < Duration.ofDays(28).toMillis()) {
                week[when.getDayOfWeek().getValue() - 1][when.getHour()] += m.people;
                seen[when.getDayOfWeek().getValue() - 1][when.getHour()]++;
            }
            int i = (int) Math.floorDiv(m.time - first, step);
            if (i >= 0 && i < count) {
                long[] s = sums[i];
                s[0] = Math.max(s[0], m.people);
                s[1] += m.messages;
                s[2] += m.files;
                s[3] += m.voice;
                s[4] += m.sent;
                s[5] += m.joined;
            }
        }
        List<Object> usual = new ArrayList<>();
        for (int d = 0; d < 7; d++) {
            List<Object> row = new ArrayList<>();
            for (int h = 0; h < 24; h++) {
                row.add(seen[d][h] == 0 ? -1 : Math.round(week[d][h] / seen[d][h] * 10) / 10.0);
            }
            usual.add(row);
        }
        return Map.of("days", days, "first", first, "step", step, "rows", sums, "week", usual, "people", hub.active());
    }

    // ---- automations

    @GetMapping("/rules")
    List<Map<String, Object>> rules(HttpServletRequest r) {
        member(r, false, "rules.edit");
        return rules.list();
    }

    /** Runs it now, as if the event had happened to whoever clicks. */
    @PostMapping("/rules/{id}/run")
    Map<String, Object> run(HttpServletRequest r, @PathVariable("id") int id) {
        String member = member(r, true, "rules.edit");
        if (!rules.runNow(id, member)) {
            throw new Problem(403, "Only its author can run it. Save it yourself to become its author.");
        }
        return Map.of("ok", true);
    }

    /** What browsers may do with the pages. */
    @Component
    static class Headers extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest r, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
            String path = r.getRequestURI();
            if (!path.startsWith("/files/") && !path.startsWith("/avatars/")) {
                response.setHeader("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data: blob:; connect-src 'self'; "
                        + "base-uri 'none'; form-action 'none'; frame-ancestors 'none'");
                response.setHeader("X-Content-Type-Options", "nosniff");
                response.setHeader("X-Frame-Options", "DENY");
                response.setHeader("Referrer-Policy", "no-referrer");
                response.setHeader("X-Robots-Tag", "noindex");
                response.setHeader("Cache-Control", path.startsWith("/api") ? "no-store" : "no-cache");
            }
            chain.doFilter(r, response);
        }
    }
}
