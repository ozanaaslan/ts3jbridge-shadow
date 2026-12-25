package com.github.ozanaaslan.ts3jbridge.shadow.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import tools.jackson.core.JacksonException;
import tools.jackson.core.json.JsonReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What a new server looks like, from a file of the operator (shadow.template): its name, groups, channels, bans and people
 * who have groups before they come. It counts for the first start only. The README describes the file. A mistake in it
 * stops the start and says where, so that nobody gets half a server.
 */
final class Template {

    /** A mistake in the file. */
    static final class Wrong extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Wrong(String what) {
            super(what);
        }
    }

    private final Path folder;
    private final Function<byte[], String> pictures;
    private final State state = new State();
    private final Map<String, State.Group> groups = new LinkedHashMap<>();
    private final Map<String, State.Channel> channels = new LinkedHashMap<>();

    /** @param pictures keeps a picture and gives its ID, or an empty text if it is none */
    private Template(Path folder, Function<byte[], String> pictures) {
        this.folder = folder;
        this.pictures = pictures;
    }

    static State read(Path file, Function<byte[], String> pictures) {
        try {
            JsonNode all = JsonMapper.builder().enable(JsonReadFeature.ALLOW_JAVA_COMMENTS, JsonReadFeature.ALLOW_TRAILING_COMMA).build().readTree(Files.readString(file));
            return new Template(file.toAbsolutePath().getParent(), pictures).server(all);
        } catch (Wrong | JacksonException e) {
            throw new IllegalStateException("The template " + file + " has a mistake: " + e.getMessage(), e);
        } catch (IOException e) {
            throw new IllegalStateException("The template " + file + " cannot be read: " + e, e);
        }
    }

    private State server(JsonNode all) throws IOException {
        only(all, "the template", "name", "welcome", "slots", "banner", "bannerLink", "groups", "channels", "people", "bans");
        state.server.name = text(all, "name", "", 60);
        state.server.welcome = text(all, "welcome", "", 1000);
        state.server.slots = all.has("slots") ? Integer.valueOf(Math.max(0, all.path("slots").asInt(0))) : null;
        state.server.banner = picture(all, "banner");
        state.server.bannerLink = text(all, "bannerLink", "", 200);
        for (JsonNode g : all.path("groups")) {
            group(g);
        }
        for (JsonNode g : all.path("groups")) {
            String parent = text(g, "inherits", "", 30);
            if (!parent.isEmpty()) {
                State.Group x = group(text(g, "name", "", 30));
                State.Group from = group(parent);
                if (from.rank >= x.rank || from.channel != x.channel) {
                    throw new Wrong("the group \"" + x.name + "\" can only inherit from one with a lower rank and of the same kind");
                }
                x.parent = from.id;
            }
        }
        for (JsonNode g : all.path("groups")) {
            for (JsonNode n : g.path("gives")) {
                State.Group x = group(text(g, "name", "", 30));
                State.Group one = group(n.asString(""));
                if (one.everybody || one.channel || one.rank >= x.rank) {
                    throw new Wrong("the group \"" + x.name + "\" can only give groups with a lower rank that are for the whole server, not \"" + one.name + "\"");
                }
                x.nodes.add("group.give." + one.id);
            }
        }
        if (state.groups.stream().filter(g -> g.everybody).count() != 1) {
            throw new Wrong("exactly one group needs \"everybody\": true");
        }
        if (state.groups.stream().noneMatch(g -> !g.everybody && !g.channel && g.nodes.contains("*"))) {
            throw new Wrong("one group needs the permission \"*\", else nobody could manage the server");
        }
        if (!state.top().nodes.contains("*")) {
            throw new Wrong("the group with the highest rank, \"" + state.top().name + "\", needs the permission \"*\"");
        }
        channels(all.path("channels"), 0, 0);
        List<State.Channel> main = state.channels.stream().filter(c -> c.main).toList();
        if (main.size() != 1 || main.get(0).text || !main.get(0).password.isEmpty()) {
            throw new Wrong("exactly one channel needs \"main\": true, where people arrive; not one only for writing or with a password");
        }
        for (JsonNode p : all.path("people")) {
            person(p);
        }
        for (JsonNode b : all.path("bans")) {
            only(b, "a ban", "teamSpeak", "name", "reason");
            State.Ban x = new State.Ban();
            x.id = state.server.next++;
            x.teamSpeak = identity(b, "a ban");
            x.member = "ts:" + x.teamSpeak; // their key is not known yet
            x.name = text(b, "name", "Somebody", 60);
            x.reason = text(b, "reason", "", 80);
            state.bans.add(x);
        }
        state.sort();
        return state;
    }

    private void group(JsonNode g) throws IOException {
        State.Group x = new State.Group();
        x.name = text(g, "name", "", 30);
        String where = "the group \"" + x.name + "\"";
        only(g, where, "name", "rank", "prefix", "icon", "inherits", "everybody", "channel", "permissions", "gives");
        if (x.name.isEmpty() || groups.putIfAbsent(key(x.name), x) != null) {
            throw new Wrong(x.name.isEmpty() ? "a group has no name" : "there are two groups \"" + x.name + "\"");
        }
        x.id = state.server.next++;
        x.everybody = g.path("everybody").asBoolean(false);
        x.channel = g.path("channel").asBoolean(false);
        x.rank = g.path("rank").asInt(0);
        if (x.everybody ? x.rank != 0 || x.channel : x.rank < 1 || x.rank > 1000) {
            throw new Wrong(where + (x.everybody ? " is for everybody, so its rank is 0" : " needs a rank from 1 to 1000"));
        }
        x.prefix = text(g, "prefix", "", 15);
        x.icon = picture(g, "icon");
        for (JsonNode n : g.path("permissions")) {
            x.nodes.add(node(n, where));
        }
        state.groups.add(x);
    }

    private static String node(JsonNode n, String where) {
        Permissions.Grant g = Permissions.parse(n.asString("").strip().toLowerCase(Locale.ROOT));
        if (g == null || g.channel() != 0) {
            throw new Wrong(where + " has something that is no permission: " + n);
        }
        return g.toString();
    }

    private void channels(JsonNode list, int parent, int depth) throws IOException {
        if (depth > 8) {
            throw new Wrong("the channels are too deep");
        }
        List<String> names = new ArrayList<>();
        for (JsonNode c : list) {
            State.Channel x = new State.Channel();
            x.name = text(c, "name", "", 40);
            String where = "the channel \"" + x.name + "\"";
            only(c, where, "name", "topic", "description", "limit", "password", "moderated", "text", "main", "icon", "permissions", "channels", "rankJoin", "rankLook", "rankRead", "rankTalk");
            if (x.name.isEmpty() || names.contains(key(x.name))) {
                throw new Wrong(x.name.isEmpty() ? "a channel has no name" : "there are two channels \"" + x.name + "\" at the same place");
            }
            names.add(key(x.name));
            x.id = state.server.next++;
            x.parent = parent;
            x.place = names.size();
            x.topic = text(c, "topic", "", 200);
            x.description = text(c, "description", "", State.DESCRIPTION);
            x.limit = Math.max(0, c.path("limit").asInt(0));
            Hub.RANKS.forEach((field, r) -> {
                int rank = c.path(field).asInt(0);
                if (rank < 0 || rank > state.top().rank) {
                    throw new Wrong(where + " has in \"" + field + "\" a rank that nobody reaches: " + rank);
                }
                r.set().accept(x, rank);
            });
            x.moderated = c.path("moderated").asBoolean(false) || x.talkRank > 0;
            x.text = c.path("text").asBoolean(false);
            x.main = c.path("main").asBoolean(false);
            x.icon = picture(c, "icon");
            String password = c.path("password").asString("");
            if (!password.isEmpty() && !x.text) {
                String salt = Secrets.text(Secrets.random(16));
                x.lock(Secrets.word(password, salt), salt);
            }
            for (Map.Entry<String, JsonNode> e : c.path("permissions").properties()) {
                State.Group g = group(e.getKey());
                for (JsonNode n : e.getValue()) {
                    g.nodes.add(x.id + ":" + node(n, where));
                }
            }
            state.channels.add(x);
            channels.putIfAbsent(key(x.name), x);
            channels(c.path("channels"), x.id, depth + 1);
        }
    }

    private void person(JsonNode p) {
        State.Expected x = new State.Expected();
        x.name = text(p, "name", "", 30);
        String where = "\"" + x.name + "\" among the people";
        only(p, where, "teamSpeak", "name", "about", "groups", "channels");
        x.teamSpeak = identity(p, where);
        x.about = text(p, "about", "", 200);
        for (JsonNode g : p.path("groups")) {
            State.Group one = group(g.asString(""));
            if (one.channel || one.everybody) {
                throw new Wrong(where + " cannot have the group \"" + one.name + "\" on the whole server");
            }
            x.groups.add(one.id);
        }
        for (Map.Entry<String, JsonNode> e : p.path("channels").properties()) {
            State.Channel c = channels.get(key(e.getKey()));
            State.Group one = group(e.getValue().asString(""));
            if (c == null || !one.channel) {
                throw new Wrong(where + (c == null ? " has a group in a channel that does not exist: \"" + e.getKey() + "\"" : " cannot have \"" + one.name + "\" in a channel, it needs \"channel\": true"));
            }
            x.rooms.put(c.id, one.id);
        }
        state.expected.put(x.teamSpeak, x);
    }

    private static String identity(JsonNode n, String where) {
        String id = n.path("teamSpeak").asString("");
        if (!id.matches("[A-Za-z0-9+/]{27}=")) {
            throw new Wrong(where + " needs \"teamSpeak\", the unique ID of a TeamSpeak identity with 28 characters");
        }
        return id;
    }

    private State.Group group(String name) {
        State.Group g = groups.get(key(name));
        if (g == null) {
            throw new Wrong("there is no group \"" + name + "\"");
        }
        return g;
    }

    /** From a file beside the template, never from elsewhere. */
    private String picture(JsonNode n, String field) throws IOException {
        String name = n.path(field).asString("");
        if (name.isEmpty()) {
            return "";
        }
        Path file = folder.resolve(name).normalize();
        String id = file.startsWith(folder.normalize()) && Files.isRegularFile(file) ? pictures.apply(Files.readAllBytes(file)) : "";
        if (id.isEmpty()) {
            throw new Wrong("the picture " + name + " is not beside the template, is too large, or is not PNG, JPEG or GIF");
        }
        return id;
    }

    private static String key(String name) {
        return name.strip().toLowerCase(Locale.ROOT);
    }

    private static String text(JsonNode n, String field, String none, int longest) {
        String s = n.path(field).asString(none).replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "").strip();
        if (s.codePointCount(0, s.length()) > longest) {
            throw new Wrong("\"" + field + "\" is longer than " + longest + " characters: " + s.substring(0, 20) + "...");
        }
        return s;
    }

    /** So that a wrong word does not go unnoticed. */
    private static void only(JsonNode n, String where, String... known) {
        if (!n.isObject()) {
            throw new Wrong(where + " is not in curly brackets");
        }
        for (String name : n.propertyNames()) {
            if (!Set.of(known).contains(name)) {
                throw new Wrong(where + " has an unknown field \"" + name + "\"");
            }
        }
    }
}
