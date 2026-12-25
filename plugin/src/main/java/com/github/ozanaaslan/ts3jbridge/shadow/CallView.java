package com.github.ozanaaslan.ts3jbridge.shadow;

import com.github.ozanaaslan.ts3jbridge.api.ui.ServerPage;
import com.github.ozanaaslan.ts3jbridge.api.ui.ServerPage.Icon;
import com.github.ozanaaslan.ts3jbridge.api.ui.ServerPage.Item;
import com.github.ozanaaslan.ts3jbridge.api.ui.ServerPage.Row;
import com.github.ozanaaslan.ts3jbridge.api.ui.ServerPage.Tone;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Shows a call like a server with one channel. On one thread, except for {@link #menu}. */
final class CallView {

    interface Actions {
        void mute(boolean value);

        void deafen(boolean value);

        void volume(int number, double value);

        void say(String text);

        void end();

        /** What other modules have for this person; 0 is the user. */
        default List<Item> more(int number) {
            return List.of();
        }

        /** Small pictures behind the name. */
        default List<java.nio.file.Path> signs(int number) {
            return List.of();
        }
    }

    private static final int HOLD = 3; // looks without sound until the light goes out, against flicker between words

    private final ServerPage page;
    private final Actions actions;
    private final String myName;
    private volatile Calls.View view;
    private volatile boolean deaf;
    private final Map<Integer, Double> volumes = new java.util.concurrent.ConcurrentHashMap<>();
    private String since = "";
    private int talking;
    private boolean careful;
    private int mine;
    private final Map<Integer, Integer> theirs = new java.util.HashMap<>();
    private List<Row> rows = List.of();

    CallView(ServerPage page, String myName, Actions actions) {
        this.page = page;
        this.myName = name(myName).isEmpty() ? "You" : name(myName);
        this.actions = actions;
        page.onSend((chat, text) -> actions.say(text)).onMenu(this::menu).onClose(actions::end).onMuteButton(speakers -> {
            if (speakers) {
                deafen(!deaf);
            } else {
                actions.mute(!view.muted());
            }
        });
    }

    private void deafen(boolean value) {
        deaf = value;
        actions.deafen(value);
    }

    void show(Calls.View v) {
        Calls.View old = view;
        view = v;
        String who = name(v.who().name());
        page.setTitle("Shadow: " + title(v));
        if (old == null || old.state() != v.state()) {
            switch (v.state()) {
                case CALLING -> page.event(Tone.NORMAL, "Calling \"" + who + "\"...");
                case CONNECTING -> page.event(Tone.NORMAL, "Connecting...");
                case TALKING -> {
                    since = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"));
                    talking = 0;
                    page.event(Tone.GOOD, "Connected to \"" + who + "\"");
                    page.event(Tone.NORMAL, "Your microphone in TeamSpeak is muted during the call. Use a headset to avoid echo.");
                }
                case ENDED -> page.event(old != null && old.state() == Calls.State.TALKING ? Tone.NORMAL : Tone.BAD, v.text());
                default -> { }
            }
        }
        draw();
    }

    private static String title(Calls.View v) {
        return name(v.who().name()) + (v.others().size() > 1 ? " +" + (v.others().size() - 1) : "");
    }

    void said(String who, String text) {
        page.message(name(who), false, text);
    }

    void own(String text) {
        page.message(myName, true, text);
    }

    /** Ten times a second: who speaks, and what is wrong. */
    void look(boolean alsoHeard) {
        Voice voice = view.voice();
        if (view.state() != Calls.State.TALKING || voice == null) {
            return;
        }
        mine = voice.mine() > Voice.SPEAKS ? HOLD : Math.max(0, mine - 1);
        for (Calls.Other o : view.others()) {
            theirs.merge(o.number(), 0, (a, b) -> Math.max(0, a - 1));
            if (voice.level(o.number()) > Voice.SPEAKS) {
                theirs.put(o.number(), HOLD);
            }
        }
        if (++talking == 20) {
            if (!voice.hasMicrophone()) {
                page.event(Tone.BAD, "No microphone was found. The others cannot hear you.");
            }
            if (!voice.hasSpeaker()) {
                page.event(Tone.BAD, "No speakers were found. You cannot hear the others.");
            }
        }
        if (alsoHeard && !careful) {
            page.event(Tone.BAD, "Careful: your microphone is on in TeamSpeak too. The people there can hear you.");
        }
        careful = alsoHeard;
        draw();
    }

    private void draw() {
        Calls.View v = view;
        boolean talks = v.state() == Calls.State.TALKING;
        String all = String.valueOf(v.others().size() + 1);
        List<Row> now = new ArrayList<>();
        if (v.state() != Calls.State.ENDED) { // like a server after leaving it
            Map<String, String> about = new LinkedHashMap<>();
            about.put("Connection", talks ? "Direct, beside the server, encrypted with keys only for this call" : "Not yet");
            if (talks) {
                about.put("Connected since", since);
                about.put("Current Clients", all);
            }
            now.add(new Row("server", 0, Icon.SERVER, "Shadow: " + title(v), false, about));
        }
        if (talks) {
            now.add(new Row("channel", 1, Icon.CHANNEL, "Private call", false, Map.of("Current Clients", all)));
            List<Row> people = new ArrayList<>();
            for (Calls.Other o : v.others()) {
                people.add(new Row("p" + o.number(), 2, o.muted() ? Icon.MICROPHONE_MUTED : theirs.getOrDefault(o.number(), 0) > 0 ? Icon.TALKING : Icon.SILENT,
                        name(o.who().name()), false, details(about(o)), null, "", actions.signs(o.number())));
            }
            people.add(new Row("me", 2, deaf ? Icon.SPEAKERS_MUTED : v.muted() ? Icon.MICROPHONE_MUTED : mine > 0 ? Icon.TALKING : Icon.SILENT, myName, true,
                    details(ordered("Connected since", since, "Microphone", v.muted() ? "Muted" : "On")), null, "", actions.signs(0)));
            people.sort(java.util.Comparator.comparing(Row::text, String.CASE_INSENSITIVE_ORDER));
            now.addAll(people);
        }
        page.setMuted(v.muted(), deaf);
        if (!now.equals(rows)) {
            rows = now;
            page.setRows(now);
        }
    }

    private static List<ServerPage.Detail> details(Map<String, String> all) {
        return all.entrySet().stream().map(e -> ServerPage.Detail.of(e.getKey(), e.getValue())).toList();
    }

    private Map<String, String> about(Calls.Other o) {
        Map<String, String> m = ordered("Connection", "Direct", "Volume", Math.round(volumes.getOrDefault(o.number(), 1.0) * 100) + " %");
        m.put("Keys", "Only for this call, forgotten afterwards");
        m.put("Number to compare", o.check() + " (the same for both of you: nobody is in between)");
        return m;
    }

    private static Map<String, String> ordered(String a, String b, String c, String d) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put(a, b);
        m.put(c, d);
        return m;
    }

    List<Item> menu(String row) {
        Calls.View v = view;
        if (v.state() == Calls.State.ENDED && row.equals(ServerPage.TAB)) {
            return List.of(); // "Close" is there anyway
        }
        if (v.state() != Calls.State.TALKING) {
            return List.of(Item.of(v.state() == Calls.State.ENDED ? "Close" : "Cancel", actions::end));
        }
        if (row.matches("p\\d{1,9}")) {
            int number = Integer.parseInt(row.substring(1));
            List<Item> steps = new ArrayList<>();
            for (int p : new int[] {25, 50, 75, 100, 125, 150, 200}) {
                steps.add(Item.check(p + " %", Math.round(volumes.getOrDefault(number, 1.0) * 100) == p, () -> {
                    volumes.put(number, p / 100.0);
                    actions.volume(number, p / 100.0);
                }));
            }
            List<Item> all = new ArrayList<>(List.of(Item.menu("Change Volume", steps).icon("volume")));
            more(all, number);
            return all;
        }
        List<Item> all = new ArrayList<>();
        all.add(Item.check("Mute Microphone", v.muted(), () -> actions.mute(!v.muted())).icon("input_muted"));
        all.add(Item.check("Mute Speakers", deaf, () -> deafen(!deaf)).icon("output_muted"));
        if (!row.equals("me")) {
            all.add(Item.of("Disconnect", actions::end).icon("disconnect"));
        }
        more(all, 0);
        return all;
    }

    private void more(List<Item> all, int number) {
        List<Item> more = actions.more(number);
        if (!more.isEmpty()) {
            all.add(Item.LINE);
            all.addAll(more);
        }
    }

    /** Names can be long or full of odd signs. */
    static String name(String name) {
        return line(name, 30);
    }

    static String line(String text, int longest) {
        String clean = text.replaceAll("[\\p{Cntrl}\\p{Cf}]", "").strip();
        return clean.codePointCount(0, clean.length()) > longest ? clean.substring(0, clean.offsetByCodePoints(0, longest)) + "..." : clean;
    }
}
