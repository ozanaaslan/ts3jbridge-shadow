package com.github.ozanaaslan.ts3jbridge.shadow.server;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a permission means. "member.kick" allows it, "-member.kick" forbids it, "member.*" is everything below, "*" is
 * everything. With the number of a channel in front, as in "12:member.kick" or "12:-voice.speak", it counts in that channel
 * and those below it.
 *
 * <p>They come in levels, the strongest last: the groups by their rank, then what somebody has for themself. The strongest
 * level that says anything decides. In it, the nearest channel goes before the whole server, the exact name before the
 * nearest wildcard, and forbidden before allowed.
 *
 * <p>Two kinds are different. Those in {@link #OPEN} are allowed as long as nothing forbids them. Those that start with
 * "quiet." say what somebody wants for themself, so neither "*" nor the rights of an owner include them.
 */
final class Permissions {

    private static final Pattern FORM = Pattern.compile("(?:(\\d{1,9}):)?(-?)((?:[a-z0-9][a-z0-9_-]*\\.)*(?:[a-z0-9][a-z0-9_-]*|\\*))");
    static final int LONGEST = 100;

    /** Those the server itself asks for, in the order for the user. Modules and bots may use others. */
    static final Map<String, String> KNOWN = new LinkedHashMap<>();

    static {
        String[] all = {
            "voice.speak", "Speak",
            "voice.talkpower", "Talk in moderated channels, let others talk",
            "video.share", "Share the screen or a camera",
            "chat.channel", "Write in the channel",
            "chat.server", "Write to everybody",
            "chat.private", "Write to one person",
            "chat.offline", "Write to people who are not here",
            "chat.poke", "Poke people",
            "files.send", "Send files and pictures",
            "sounds.play", "Play the sounds of the server",
            "sounds.edit", "Add, rename and delete sounds",
            "whiteboard.use", "See the whiteboard of a channel and draw on it",
            "channel.join", "Enter channels",
            "channel.join.locked", "Enter without the password",
            "channel.join.full", "Enter although it is full",
            "channel.look", "See who is in a channel",
            "channel.description", "Read the description of a channel",
            "channel.create.temporary", "Create temporary channels",
            "channel.create.permanent", "Create lasting channels",
            "channel.edit", "Edit channels",
            "channel.delete", "Delete channels",
            "channel.clear", "Clear the log of text channels",
            "member.move", "Move people",
            "member.kick.channel", "Kick from the channel",
            "member.kick.server", "Kick from the server",
            "member.ban", "Ban",
            "member.disturb", "Poke people and write to them although they want quiet",
            "quiet.poke", "Is not poked",
            "quiet.chat", "Gets no messages from others",
            "member.report", "Report people",
            "member.reports", "See reports and close them",
            "member.warn", "Warn people",
            "member.describe", "Change the description of others",
            "member.avatar", "Delete the avatar of others",
            "member.confirm", "Confirm identities",
            "group.give", "Give groups to people",
            "group.edit", "Edit groups and permissions",
            "server.edit", "Edit the server",
            "server.slots", "Change the number of slots",
            "server.tunnel", "Open and close the tunnel, see its link",
            "server.address", "See the IP addresses of people",
            "server.log", "See the log",
            "web.login", "Use the web panel",
            "web.stats", "See statistics",
            "rules.edit", "Make automations",
            "rules.script", "Write scripts for them",
            "bot.edit", "Make bots",
            "bot.listen", "Bots: hear what happens",
            "bot.read", "Bots: read the chats of the channels"};
        for (int i = 0; i < all.length; i += 2) {
            KNOWN.put(all[i], all[i + 1]);
        }
    }

    static final java.util.Set<String> OPEN = java.util.Set.of("channel.look", "channel.description");
    private static final String QUIET = "quiet.";
    private static final Map<String, Grant> PARSED = new java.util.concurrent.ConcurrentHashMap<>();

    /** @param channel 0 for the whole server */
    record Grant(int channel, boolean allow, String node) {
        @Override
        public String toString() {
            return (channel == 0 ? "" : channel + ":") + (allow ? "" : "-") + node;
        }
    }

    /**
     * @param name of the group, or empty for what somebody has for themself
     * @param rank of the group, 0 for what is none or counts only in a channel
     */
    record Level(String name, int rank, List<Grant> grants, Map<Integer, Map<String, Grant>> found) {
        Level(String name, List<Grant> grants) {
            this(name, 0, grants);
        }

        Level(String name, int rank, List<Grant> grants) {
            this(name, rank, grants, new java.util.HashMap<>());
            for (Grant g : grants) {
                found.computeIfAbsent(g.channel, c -> new java.util.HashMap<>()).merge(g.node, g, (a, b) -> a.allow ? b : a);
            }
        }
    }

    /** What decided. */
    record Decision(Level level, Grant grant) {}

    private Permissions() {}

    /** @return null if it is none */
    static Grant parse(String text) {
        Grant known = PARSED.get(text);
        if (known != null) {
            return known;
        }
        Matcher m = text.length() > LONGEST ? null : FORM.matcher(text);
        if (m == null || !m.matches()) {
            return null;
        }
        Grant g = new Grant(m.group(1) == null ? 0 : Integer.parseInt(m.group(1)), m.group(2).isEmpty(), m.group(3));
        if (PARSED.size() > 20_000) {
            PARSED.clear();
        }
        PARSED.put(text, g);
        return g;
    }

    static List<Grant> parse(Collection<String> texts) {
        List<Grant> all = new ArrayList<>();
        for (String s : texts) {
            Grant g = parse(s);
            if (g != null) {
                all.add(g);
            }
        }
        return all;
    }

    /**
     * @param levels the strongest last
     * @param path the channel it is about, and those above it, the nearest first; empty for the whole server
     */
    static boolean allows(List<Level> levels, String node, List<Integer> path) {
        Decision d = decide(levels, node, path);
        return d == null ? OPEN.contains(node) : d.grant.allow;
    }

    /** As above, with what decided; null if nothing says anything, and then only {@link #OPEN} is allowed. */
    static Decision decide(List<Level> levels, String node, List<Integer> path) {
        List<String> names = new ArrayList<>(List.of(node));
        for (int dot = node.lastIndexOf('.'); dot > 0; dot = node.lastIndexOf('.', dot - 1)) {
            names.add(node.substring(0, dot) + ".*");
        }
        if (!node.startsWith(QUIET)) {
            names.add("*");
        }
        List<Integer> places = new ArrayList<>(path);
        places.add(0);
        for (int i = levels.size() - 1; i >= 0; i--) {
            Level level = levels.get(i);
            for (int place : places) {
                Map<String, Grant> there = level.found.get(place);
                for (String name : there == null ? List.<String>of() : names) {
                    Grant g = there.get(name);
                    if (g != null) {
                        return new Decision(level, g);
                    }
                }
            }
        }
        return null;
    }

    /** Whether somebody with these levels has all of what this one gives or forbids. */
    static boolean covers(List<Level> levels, Grant g, List<Integer> path) {
        if (g.node.startsWith(QUIET)) {
            return true; // gives nobody any power
        }
        if (!allows(levels, g.node, path)) {
            return false;
        }
        String start = g.node.equals("*") ? "" : g.node.endsWith(".*") ? g.node.substring(0, g.node.length() - 1) : null;
        return start == null || KNOWN.keySet().stream().filter(n -> n.startsWith(start)).filter(n -> !n.startsWith(QUIET)).allMatch(n -> allows(levels, n, path));
    }
}
