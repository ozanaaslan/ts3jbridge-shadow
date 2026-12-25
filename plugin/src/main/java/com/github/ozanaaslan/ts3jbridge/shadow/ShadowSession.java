package com.github.ozanaaslan.ts3jbridge.shadow;

import com.github.ozanaaslan.ts3jbridge.api.event.Subscription;
import com.github.ozanaaslan.ts3jbridge.api.ui.ServerPage;
import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;
import java.util.function.Function;

/**
 * A Shadow server or a private call the user is in, for other modules. They name {@code shadow} in {@code depends} of their
 * module.json and get it from an event or from {@link ShadowModule#sessions()}. All of it may be called on any thread.
 */
public interface ShadowSession {

    /** A message from the log of a text channel.
     *
     *  @param number goes up from message to message
     *  @param time in milliseconds since 1970
     *  @param file null if there is none, or if the server has deleted it */
    record Post(long number, long time, Person person, boolean own, String text, Shared file) {}

    /** @param member the same on every visit; empty in a call without a server
     *  @param teamSpeak the unique ID they say they have in TeamSpeak, or empty
     *  @param confirmed whether somebody checked that ID */
    record Person(int id, String member, String name, int channel, boolean muted, boolean deafened, boolean away, boolean talking,
                  String teamSpeak, boolean confirmed) {
        /** The ID of the private chat with them, for {@link ShadowSession#say(String, String)}. */
        public String chat() {
            return "p" + (member.isEmpty() ? String.valueOf(id) : member);
        }
    }

    /** The ID of the chat with everybody on the server. */
    String SERVER = "";
    /** The ID of the chat in the own channel, and the only one in a call. */
    String CHANNEL = "channel";

    /** A file in the chat. It is on the server for a while.
     *  @param key only the two people of a private chat have it, so the server cannot read the file; empty in the other chats */
    record Shared(String id, String name, long size, String key) {
        public Shared(String id, String name, long size) {
            this(id, name, size, "");
        }
    }

    /** @param parent 0 for none */
    record Channel(int id, int parent, String name, String topic) {}

    /** Whether this is a server, or else a call between two people. */
    boolean isServer();

    String name();

    boolean isConnected();

    /** Empty while there is no connection. */
    Optional<Person> self();

    /** Everybody, with the user. */
    List<Person> people();

    /** In the order of the tree; none in a call. */
    List<Channel> channels();

    /** Writes to the own channel, or to the other person in a call, as if the user had typed it. */
    void say(String text);

    /** Writes to one person. */
    void sayTo(Person person, String text);

    /** Gets more of the log of a text channel whose chat is open; comes as {@link ShadowEvent.Log}. */
    default void older(String chat) { }

    /** Writes in this chat: {@link #SERVER}, {@link #CHANNEL}, {@link Person#chat()}, or "t" and the number of a text channel. */
    void say(String chat, String text);

    /** The largest file in bytes that can be sent here, 0 for none. */
    long largestFile();

    /** Whether the voice channel that one is in is encrypted with its password, so that the server cannot read it. */
    default boolean isEncrypted() {
        return false;
    }

    /**
     * Sends a file into a chat over the server.
     *
     * @param progress gets 0 to 1
     */
    CompletableFuture<Shared> share(String chat, Path file, DoubleConsumer progress);

    /** Gets a file of the chat and writes it here, over what is there. */
    CompletableFuture<Path> fetch(Shared file, Path to, DoubleConsumer progress);

    /** The address of a file for a browser. */
    String link(Shared file);

    /** The picture of this person on this computer, if they have one and it is here already. */
    Optional<Path> avatar(Person person);

    /** The ID of the chat whose tab is in front. */
    String chatInFront();

    /** Gets that ID whenever it changes. */
    Subscription onChat(Consumer<String> handler);

    /** Gets the ID of the chat and what the user typed, before it is sent. If it returns true, it is not. */
    Subscription onWrite(BiPredicate<String, String> handler);

    /** The tab, to put a page over its chat, for example. */
    ServerPage page();

    void poke(Person person, String text);

    /**
     * The people in the channel of the user whose modules take part in this, as a circle of the module Direct connections, but
     * over the server: nobody is asked, nobody sees an address, and what goes to several people is uploaded once. It ends when
     * the user changes the channel; then get a new one. Set its handlers at once. Its people have the number of
     * {@link com.github.ozanaaslan.ts3jbridge.direct.Person#id()} from here, their {@link Person#member()} as uid, and a server number below 0.
     *
     * @param kind small letters, digits and hyphens
     * @return empty without a server
     */
    default Optional<com.github.ozanaaslan.ts3jbridge.direct.Circle> circle(String kind) {
        return Optional.empty();
    }

    /** How many kbit/s the user may send for a video over the server, 0 for no videos. */
    default int video() {
        return 0;
    }

    /** More entries for the right click on a person, also on the user. Asked on TeamSpeak's thread. */
    default Subscription onMenu(Function<Person, List<ServerPage.Item>> entries) {
        return () -> { };
    }

    /**
     * A small picture behind the name of somebody in the tree.
     *
     * @param key one for each kind of sign
     * @param picture null for none
     */
    default void sign(int person, String key, BufferedImage picture) { }

    /** A short sound for the user, if they have not muted it. @param sound 48000 values a second, one channel */
    default void play(short[] sound) { }

    /** Something that sounds until it is over. */
    interface Playing {
        void stop();

        boolean isPlaying();
    }

    /**
     * Plays a sound to the others through the microphone of the user. Nobody hears it while that is muted, or without one.
     *
     * @param sound  48000 values a second, one channel
     * @param others how loud for them, 1 is as it is
     * @return empty without a connection
     */
    default Optional<Playing> speak(short[] sound, double others) {
        return Optional.empty();
    }

    /** Plays a sound to the user alone; empty without a connection. */
    default Optional<Playing> listen(short[] sound, double volume) {
        return Optional.empty();
    }

    /** One of the sounds that everybody on the server can play. @param by who brought it */
    record Sound(String id, String name, double seconds, String by) {}

    /** The soundboard of the server. {@link ShadowEvent.Sounds} tells when it is another one. */
    default List<Sound> sounds() {
        return List.of();
    }

    /** How long a sound of the server can be in seconds; 0 if it takes none. */
    default int longestSound() {
        return 0;
    }

    /** Plays it to everybody in the channel, also to the user, instead of the last one that the user played. */
    default void playSound(String id) { }

    /** Ends what the user plays with {@link #playSound}. */
    default void stopSound() { }

    /** Gets it: 48000 values a second, one channel. */
    default CompletableFuture<short[]> sound(String id) {
        return CompletableFuture.failedFuture(new java.io.IOException("There is no server for sounds."));
    }

    /** Brings one to the server for everybody. */
    default CompletableFuture<Void> addSound(String name, short[] sound) {
        return CompletableFuture.failedFuture(new java.io.IOException("There is no server for sounds."));
    }

    default void renameSound(String id, String name) { }

    default void removeSound(String id) { }

    /** Whether the user may do that in the channel where they are, such as "sounds.play". */
    default boolean may(String permission) {
        return false;
    }

    /** More entries for the right click on a channel. Asked on TeamSpeak's thread. */
    default Subscription onChannelMenu(Function<Channel, List<ServerPage.Item>> entries) {
        return () -> { };
    }

    /** Switches the channel; asks the user if it has a password. */
    void join(Channel channel);
}
