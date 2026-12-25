package com.github.ozanaaslan.ts3jbridge.shadow.server;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.MapKeyColumn;
import jakarta.persistence.Table;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.hibernate.annotations.ColumnDefault;

/**
 * Everything that stays when the server is restarted. The server works with this copy in memory, so that sound never waits
 * for the database; {@link Storage} writes what has changed.
 */
final class State {

    static final int DESCRIPTION = 8000;

    Server server = new Server();
    List<Channel> channels = new ArrayList<>();
    List<Group> groups = new ArrayList<>();
    Map<String, Member> members = new LinkedHashMap<>(); // by the ID of their key
    List<Ban> bans = new ArrayList<>();
    List<Mail> mails = new ArrayList<>();               // for people who are not here
    List<Rule> rules = new ArrayList<>();               // automations
    Map<String, Key> keys = new LinkedHashMap<>();       // unused privilege keys, by their hash
    Map<String, Expected> expected = new LinkedHashMap<>(); // by their TeamSpeak ID

    /** The one row about the server itself. */
    @Entity(name = "ShadowServerRow")
    @Table(name = "shadow_server")
    static class Server {
        @Id
        public int id = 1;
        public String name = "";
        @Column(length = 1000)
        public String welcome = "";
        public Integer slots;        // null: as in the settings of the operator
        @Column(name = "password_hash")
        public String password;      // the same; empty: none
        @Column(length = 10)
        public String codec;         // the same
        @ColumnDefault("''")
        public String banner = "";     // the ID of a picture, kept with the avatars
        @ColumnDefault("''")
        @Column(name = "banner_link")
        public String bannerLink = "";
        @Column(name = "next_id")
        public int next = 1; // number for the next channel, group or ban
    }

    @Entity
    @Table(name = "shadow_channel")
    static class Channel {
        @Id
        public int id;
        @Column(name = "parent_id")
        public int parent;
        public String name = "";
        @Column(length = 500)
        public String topic = "";
        @Column(name = "password_hash")
        public String password = ""; // empty: none
        @ColumnDefault("''")
        @Column(name = "password_salt", length = 30)
        public String salt = "";     // not empty: everything in it is encrypted with the password, see ChannelKey in the client

        /** @param word what clients make of the password with this salt; empty for none */
        void lock(String word, String with) {
            password = word.isEmpty() ? "" : Secrets.password(word);
            salt = word.isEmpty() ? "" : with;
        }

        @Column(name = "max_people")
        public int limit;            // 0: no limit
        @Column(length = DESCRIPTION)
        public String description = ""; // BB code
        @Column(name = "is_default")
        public boolean main;         // where people arrive
        @Column(name = "is_temporary")
        public boolean temporary;    // goes with the last person in it
        public boolean moderated;    // only people with talk power can speak
        @ColumnDefault("false")
        @Column(name = "only_text")
        public boolean text;         // nobody goes into it; whoever may join it can read it
        @ColumnDefault("''")
        @Column(name = "owner_id", length = 64)
        public String owner = "";    // the member who made it; manages it and those below
        // the lowest rank of a group for these things, 0 for any; see State.decide
        @ColumnDefault("0")
        @Column(name = "join_rank")
        public int joinRank;
        @ColumnDefault("0")
        @Column(name = "look_rank")
        public int lookRank;         // who is in it
        @ColumnDefault("0")
        @Column(name = "read_rank")
        public int readRank;         // its description
        @ColumnDefault("0")
        @Column(name = "talk_rank")
        public int talkRank;         // if it is moderated; only in this channel, the others also count below it
        public int place;            // among those with the same parent
        @ColumnDefault("''")
        public String icon = "";     // the ID of a picture, kept with the avatars
    }

    @Entity(name = "ShadowGroup")
    @Table(name = "shadow_group")
    static class Group {
        @Id
        public int id;
        public String name = "";
        @Column(name = "hierarchy")
        public int rank;             // more is mightier
        @Column(name = "parent_id")
        public int parent;           // gives this one its permissions too; 0: none
        @Column(length = 20)
        public String prefix = "";   // before the names of its members
        @ColumnDefault("''")
        public String icon = "";     // the ID of a picture, kept with the avatars; beside the names
        @ElementCollection(fetch = FetchType.EAGER)
        @CollectionTable(name = "shadow_group_permission", joinColumns = @JoinColumn(name = "group_id"))
        @Column(name = "node", length = Permissions.LONGEST)
        public Set<String> nodes = new TreeSet<>(); // see Permissions
        public boolean everybody;    // this one counts for all, also without being given
        @ColumnDefault("false")
        @Column(name = "only_channel")
        public boolean channel;      // given for one channel, and counts there and below
    }

    @Entity(name = "ShadowMember")
    @Table(name = "shadow_member")
    static class Member {
        @Id
        @Column(length = 64)
        public String id = "";
        public String name = "";
        @Column(name = "teamspeak_id")
        public String teamSpeak = ""; // the unique ID they say they have
        public boolean confirmed;     // somebody with the right has checked it
        @ElementCollection(fetch = FetchType.EAGER)
        @CollectionTable(name = "shadow_member_group", joinColumns = @JoinColumn(name = "member_id"))
        @MapKeyColumn(name = "group_id")
        @Column(name = "expires_at")
        public Map<Integer, Long> groups = new TreeMap<>(); // until when; 0: for ever
        @ElementCollection(fetch = FetchType.EAGER)
        @CollectionTable(name = "shadow_member_permission", joinColumns = @JoinColumn(name = "member_id"))
        @MapKeyColumn(name = "node", length = Permissions.LONGEST)
        @Column(name = "expires_at")
        public Map<String, Long> nodes = new TreeMap<>(); // only for them, stronger than those of the groups
        @ElementCollection(fetch = FetchType.EAGER)
        @CollectionTable(name = "shadow_member_channel", joinColumns = @JoinColumn(name = "member_id"))
        @MapKeyColumn(name = "channel_id")
        @Column(name = "group_id")
        public Map<Integer, Integer> rooms = new TreeMap<>(); // the group they have in a channel
        public String about = "";     // a description that others see
        public String avatar = "";    // the ID of the picture, or empty
        @ColumnDefault("''")
        @Column(name = "public_key")
        public String key = "";       // their identity
        @ColumnDefault("''")
        @Column(name = "box_key")
        public String box = "";       // for messages only they can read, signed with it
        @Column(name = "last_seen")
        public long seen;
        @ColumnDefault("0")
        @Column(name = "first_seen")
        public long first;
        @ColumnDefault("0")
        public long visits;
        @ColumnDefault("0")
        @Column(name = "online_seconds")
        public long online;           // without the visit of now, like the others
        @ColumnDefault("0")
        @Column(name = "voice_seconds")
        public long voice;
        @ColumnDefault("0")
        public long messages;
        @ColumnDefault("''")
        @Column(name = "token_hash", length = 64)
        public String token = "";     // only bots have one, they come over HTTP
    }

    /** Not in the copy in memory. */
    @Entity(name = "ShadowAvatar")
    @Table(name = "shadow_avatar")
    static class Avatar {
        @Id
        @Column(length = 64)
        public String id = "";
        @Column(length = Shelf.AVATAR)
        public byte[] picture = new byte[0];

        Avatar() { }

        Avatar(String id, byte[] picture) {
            this.id = id;
            this.picture = picture;
        }
    }

    /** A sound that everybody can play. Not in the copy in memory. */
    @Entity(name = "ShadowSound")
    @Table(name = "shadow_sound")
    static class Sound {
        @Id
        @Column(length = 64)
        public String id = "";
        public String name = "";
        @Column(name = "member_id", length = 64)
        public String member = "";    // who brought it
        @Column(name = "duration")
        public int milliseconds;
        @Column(name = "added_at")
        public long time;
        @Column(length = Sounds.LARGEST)
        public byte[] data = new byte[0];
    }

    @Entity
    @Table(name = "shadow_ban")
    static class Ban {
        @Id
        public int id;
        @Column(name = "member_id")
        public String member = "";
        @Column(name = "teamspeak_id")
        public String teamSpeak = "";
        public String name = "";
        public String reason = "";
        @Column(name = "ends_at")
        public long until;            // 0: for ever
    }

    /** A message in a text channel. Not in the copy in memory. */
    @Entity(name = "ShadowPost")
    @Table(name = "shadow_post", indexes = @Index(columnList = "channel_id, id"))
    static class Post {
        @Id
        public long id;               // goes up with the time
        @Column(name = "channel_id")
        public int channel;
        @Column(name = "sent_at")
        public long time;
        @Column(name = "member_id", length = 64)
        public String member = "";    // empty: an automation
        public String name = "";
        @Column(length = 8000)
        public String text = "";
        @Column(name = "file_id", length = 64)
        public String file = "";      // empty: none; the file itself is deleted much earlier
        @Column(name = "file_name", length = 300)
        public String fileName = "";
        @Column(name = "file_size")
        public long fileSize;
    }

    /** A message for somebody who is not here. */
    @Entity(name = "ShadowMail")
    @Table(name = "shadow_mail")
    static class Mail {
        @Id
        public int id;
        @Column(length = 64)
        public String receiver = "";
        @Column(length = 64)
        public String sender = "";
        public String name = "";      // of the sender
        @Column(length = 24_000)
        public String text = "";      // sealed for the receiver, except from the server
        @Column(name = "sent_at")
        public long time;
    }

    /**
     * Somebody who has groups here already, though they have not been here yet, such as from an older server. They get them
     * once somebody has confirmed that the TeamSpeak ID is theirs.
     */
    @Entity(name = "ShadowExpected")
    @Table(name = "shadow_expected")
    static class Expected {
        @Id
        @Column(name = "teamspeak_id", length = 64)
        public String teamSpeak = "";
        public String name = "";
        public String about = "";
        @ElementCollection(fetch = FetchType.EAGER)
        @CollectionTable(name = "shadow_expected_group", joinColumns = @JoinColumn(name = "teamspeak_id"))
        @Column(name = "group_id")
        public Set<Integer> groups = new TreeSet<>();
        @ElementCollection(fetch = FetchType.EAGER)
        @CollectionTable(name = "shadow_expected_channel", joinColumns = @JoinColumn(name = "teamspeak_id"))
        @MapKeyColumn(name = "channel_id")
        @Column(name = "group_id")
        public Map<Integer, Integer> rooms = new TreeMap<>();
    }

    /** An automation, see {@link Rules}. It may do what its author may. */
    @Entity(name = "ShadowRule")
    @Table(name = "shadow_rule")
    static class Rule {
        @Id
        public int id;
        public String name = "";
        @Column(name = "author_id", length = 64)
        public String author = "";
        @Column(name = "is_on")
        public boolean on;
        @Column(length = 40_000)
        public String body = "{}";    // JSON
        @Column(length = 40_000)
        public String memory = "{}";  // what it remembers, JSON
    }

    /** One line of the log. Not in the copy in memory, like the numbers. */
    @Entity(name = "ShadowEntry")
    @Table(name = "shadow_log", indexes = {@Index(name = "shadow_log_target", columnList = "target_id"), @Index(name = "shadow_log_kind", columnList = "kind")})
    static class Entry {
        @Id
        @GeneratedValue(strategy = GenerationType.IDENTITY)
        public Long id;
        @Column(name = "happened_at")
        public long time;
        @Column(length = 20)
        public String kind = "";
        @Column(name = "actor_id", length = 64)
        public String actor = "";
        @Column(name = "actor_name")
        public String actorName = "";
        @Column(name = "target_id", length = 64)
        public String target = "";
        @Column(name = "target_name")
        public String targetName = "";
        @Column(length = 500)
        public String text = "";
        @Column(name = "is_open")
        public boolean pending;       // a report nobody has dealt with
    }

    /** What happened in one stretch of time. */
    @Entity(name = "ShadowMetric")
    @Table(name = "shadow_metric")
    static class Metric {
        @Id
        @Column(name = "started_at")
        public long time;
        @Column(name = "people")
        public int people;            // the most at once
        public long messages;
        public long files;
        @Column(name = "voice_seconds")
        public long voice;
        @Column(name = "bytes_sent")
        public long sent;             // sound only
        public int joined;
    }

    @Entity(name = "ShadowKey")
    @Table(name = "shadow_privilege_key")
    static class Key {
        @Id
        @Column(name = "key_hash", length = 64)
        public String hash = "";
        @Column(name = "group_id")
        public int group;

        Key() { }

        Key(String hash, int group) {
            this.hash = hash;
            this.group = group;
        }
    }

    Member member(String id) {
        return members.computeIfAbsent(id, k -> {
            Member m = new Member();
            m.id = k;
            return m;
        });
    }

    /** In the order of the tree. */
    void sort() {
        channels.sort(java.util.Comparator.comparingInt((Channel c) -> c.place).thenComparingInt(c -> c.id));
    }

    Channel main() {
        return channels.stream().filter(c -> c.main).findFirst().orElse(channels.get(0));
    }

    Channel channel(int id) {
        return channels.stream().filter(c -> c.id == id).findFirst().orElse(null);
    }

    Group group(int id) {
        return groups.stream().filter(g -> g.id == id).findFirst().orElse(null);
    }

    /** The one with the highest rank. */
    Group top() {
        return groups.stream().filter(g -> !g.channel).max(java.util.Comparator.comparingInt((Group g) -> g.rank).thenComparingInt(g -> -g.id)).orElseThrow();
    }

    /** Those of this member, and the one that everybody has. */
    List<Group> groups(Member m) {
        long now = System.currentTimeMillis();
        return groups.stream().filter(g -> g.everybody || !g.channel && m != null && m.groups.containsKey(g.id) && (m.groups.get(g.id) == 0 || m.groups.get(g.id) > now)).toList();
    }

    int rank(Member m) {
        return groups(m).stream().mapToInt(g -> g.rank).max().orElse(0);
    }

    /** The one they have in this channel, or in the nearest above it; null for none. */
    Group group(Member m, Channel c) {
        return m == null || m.rooms.isEmpty() ? null : path(c).stream().map(id -> group(m.rooms.getOrDefault(id, 0))).filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    /** What counts for this member, the strongest last. */
    List<Permissions.Level> levels(Member m) {
        List<Permissions.Level> levels = levels(groups(m));
        if (m != null) { // the deeper the stronger
            m.rooms.entrySet().stream().filter(e -> channel(e.getKey()) != null && group(e.getValue()) != null).sorted(java.util.Comparator.comparingInt(e -> path(channel(e.getKey())).size()))
                    .forEach(e -> levels(List.of(group(e.getValue()))).forEach(l -> levels.add(new Permissions.Level(l.name(),
                            l.grants().stream().filter(g -> g.channel() == 0).map(g -> new Permissions.Grant(e.getKey(), g.allow(), g.node())).toList()))));
        }
        if (m != null && !m.nodes.isEmpty()) {
            long now = System.currentTimeMillis();
            levels.add(new Permissions.Level("", Permissions.parse(m.nodes.entrySet().stream().filter(e -> e.getValue() == 0 || e.getValue() > now).map(Map.Entry::getKey).toList())));
        }
        return levels;
    }

    /** What counts for somebody who has only this group. */
    List<Permissions.Level> levels(Group one) {
        return levels(groups.stream().filter(g -> g.everybody || g == one).toList());
    }

    /** What this group allows, also through those it inherits from. What everybody has does not count. */
    List<Permissions.Grant> brings(Group group) {
        Set<Group> all = new java.util.LinkedHashSet<>();
        for (Group x = group; x != null && !x.everybody && all.add(x); x = group(x.parent)) {
            // and the one above it
        }
        return all.stream().flatMap(x -> x.nodes.stream()).map(Permissions::parse).filter(x -> x != null && x.allow()).toList();
    }

    private List<Permissions.Level> levels(List<Group> given) {
        Set<Group> all = new java.util.HashSet<>();
        for (Group g : given) {
            for (Group x = g; x != null && all.add(x); x = group(x.parent)) {
                // and the one above it
            }
        }
        return new ArrayList<>(all.stream().sorted(java.util.Comparator.comparingInt((Group g) -> g.rank).thenComparingInt(g -> g.id))
                .map(g -> new Permissions.Level(g.name, g.channel ? 0 : g.rank, Permissions.parse(g.nodes))).toList());
    }

    /**
     * What decides in this channel. If it or the nearest one above it with a number asks for a rank, whoever has a lower one
     * may not, except with a permission for just this channel (or one between the two). The number itself allows nothing.
     *
     * @return null if nothing says anything
     */
    Permissions.Decision decide(List<Permissions.Level> levels, String node, Channel c) {
        List<Integer> path = path(c);
        Permissions.Decision d = Permissions.decide(levels, node, path);
        java.util.function.ToIntFunction<Channel> number = switch (node) {
            case "channel.join" -> x -> x.joinRank;
            case "channel.look" -> x -> x.lookRank;
            case "channel.description" -> x -> x.readRank;
            default -> null;
        };
        for (int i = 0; number != null && i < path.size(); i++) {
            int asked = number.applyAsInt(channel(path.get(i)));
            if (asked > 0) {
                boolean own = d != null && d.grant().channel() != 0 && path.indexOf(d.grant().channel()) <= i;
                return own || levels.stream().mapToInt(Permissions.Level::rank).max().orElse(0) >= Math.min(asked, top().rank) ? d
                        : new Permissions.Decision(new Permissions.Level("needs rank " + asked, List.of()), new Permissions.Grant(path.get(i), false, node));
            }
        }
        return d;
    }

    boolean allows(List<Permissions.Level> levels, String node, Channel c) {
        Permissions.Decision d = decide(levels, node, c);
        return d == null ? Permissions.OPEN.contains(node) : d.grant().allow();
    }

    /** The channel and those above it, the nearest first. */
    List<Integer> path(Channel c) {
        List<Integer> path = new ArrayList<>();
        for (Channel x = c; x != null && path.size() < 20; x = channel(x.parent)) {
            path.add(x.id);
        }
        return path;
    }
}
