package com.github.ozanaaslan.ts3jbridge.shadow;

import com.github.ozanaaslan.ts3jbridge.api.event.Event;

/** What happens on Shadow servers and in private calls. Modules subscribe as to any other event. */
public abstract class ShadowEvent extends Event {

    private final ShadowSession session;

    ShadowEvent(ShadowSession session) {
        this.session = session;
    }

    public ShadowSession session() {
        return session;
    }

    public static final class Connected extends ShadowEvent {
        Connected(ShadowSession s) {
            super(s);
        }
    }

    public static final class Disconnected extends ShadowEvent {
        Disconnected(ShadowSession s) {
            super(s);
        }
    }

    /** The tab of a server was closed; it does not come back. */
    public static final class Closed extends ShadowEvent {
        Closed(ShadowSession s) {
            super(s);
        }
    }

    /** The microphone is on this server now, and no longer on another one: it is the first of {@link ShadowModule#sessions()}. */
    public static final class Speaking extends ShadowEvent {
        Speaking(ShadowSession s) {
            super(s);
        }
    }

    /** Something one person did. */
    public abstract static class ByPerson extends ShadowEvent {
        private final ShadowSession.Person person;

        ByPerson(ShadowSession s, ShadowSession.Person person) {
            super(s);
            this.person = person;
        }

        public ShadowSession.Person person() {
            return person;
        }
    }

    /** Somebody connected to the server. */
    public static final class Joined extends ByPerson {
        Joined(ShadowSession s, ShadowSession.Person p) {
            super(s, p);
        }
    }

    /** Somebody left the server. */
    public static final class Left extends ByPerson {
        Left(ShadowSession s, ShadowSession.Person p) {
            super(s, p);
        }
    }

    /** Somebody, maybe the user, is in another channel now. */
    public static final class Moved extends ByPerson {
        private final int from;

        Moved(ShadowSession s, ShadowSession.Person p, int from) {
            super(s, p);
            this.from = from;
        }

        /** The ID of the channel before; the new one is in {@link #person()}. */
        public int from() {
            return from;
        }
    }

    /** Somebody, maybe the user, began or stopped to talk. */
    public static final class Talking extends ByPerson {
        Talking(ShadowSession s, ShadowSession.Person p) {
            super(s, p);
        }

        public boolean isTalking() {
            return person().talking();
        }
    }

    /** Somebody, maybe the user, wrote something or sent a file. */
    public static final class Message extends ByPerson {
        /** Who can read it. */
        public enum To { CHANNEL, SERVER, PRIVATE }

        private final To to;
        private final String chat;
        private final boolean own;
        private final String text;
        private final ShadowSession.Shared file;

        Message(ShadowSession s, ShadowSession.Person p, String chat, boolean own, String text, ShadowSession.Shared file) {
            super(s, p);
            this.to = chat.equals(ShadowSession.SERVER) ? To.SERVER : chat.equals(ShadowSession.CHANNEL) || chat.startsWith("t") ? To.CHANNEL : To.PRIVATE;
            this.chat = chat;
            this.own = own;
            this.text = text;
            this.file = file;
        }

        /** Whether the user wrote it. */
        public boolean isOwn() {
            return own;
        }

        /** For {@link ShadowSession#say(String, String)}. */
        public String chat() {
            return chat;
        }

        /** Empty if it is only text. */
        public java.util.Optional<ShadowSession.Shared> file() {
            return java.util.Optional.ofNullable(file);
        }

        public To to() {
            return to;
        }

        public String text() {
            return text;
        }
    }

    /** A part of the log of a text channel, after its chat was opened or because somebody asked with {@link ShadowSession#older}. */
    public static final class Log extends ShadowEvent {
        private final String chat;
        private final java.util.List<ShadowSession.Post> posts;
        private final boolean older;
        private final boolean more;

        Log(ShadowSession s, String chat, java.util.List<ShadowSession.Post> posts, boolean older, boolean more) {
            super(s);
            this.chat = chat;
            this.posts = java.util.List.copyOf(posts);
            this.older = older;
            this.more = more;
        }

        public String chat() {
            return chat;
        }

        /** The oldest first. */
        public java.util.List<ShadowSession.Post> posts() {
            return posts;
        }

        /** Whether they come before those that are there; otherwise they are all there is now. */
        public boolean isOlder() {
            return older;
        }

        /** Whether there are still older ones. */
        public boolean hasMore() {
            return more;
        }
    }

    /** Something the user should know at once: a missing right, a file that was not sent, a lost connection. */
    public static final class Problem extends ShadowEvent {
        private final String text;

        Problem(ShadowSession s, String text) {
            super(s);
            this.text = text;
        }

        public String text() {
            return text;
        }
    }

    /** The soundboard of the server is another one. */
    public static final class Sounds extends ShadowEvent {
        Sounds(ShadowSession s) {
            super(s);
        }
    }

    public static final class Poked extends ByPerson {
        private final String text;

        Poked(ShadowSession s, ShadowSession.Person p, String text) {
            super(s, p);
            this.text = text;
        }

        public String text() {
            return text;
        }
    }
}
