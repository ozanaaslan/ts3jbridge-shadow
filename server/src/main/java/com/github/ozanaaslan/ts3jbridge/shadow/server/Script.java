package com.github.ozanaaslan.ts3jbridge.shadow.server;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.mozilla.javascript.BaseFunction;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.ContextFactory;
import org.mozilla.javascript.RhinoException;
import org.mozilla.javascript.ScriptRuntime;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * An automation in JavaScript. It sees nothing of Java and of the computer, only what stands in {@link #START}, and has a few
 * seconds of computing time. Everything it does goes the way of the blocks, with the same rights.
 */
final class Script {

    private static final long SECONDS = 3;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String TIME = "shadow.time";

    /** What scripts can use. */
    private static final String START = """
            var event = JSON.parse(__ask('event', '{}'));
            var server = (function (ask) {
                function call(kind, m) { return JSON.parse(ask(kind, JSON.stringify(m || {}))); }
                function id(x) { return x && typeof x === 'object' ? (x.who === undefined ? x.id : x.who) : x; }
                function act(t, m) { m.t = t; return call('act', m); }
                return Object.freeze({
                    people: function () { return call('people'); },
                    channels: function () { return call('state').channels; },
                    groups: function () { return call('state').groups; },
                    name: function () { return call('state').name; },
                    say: function (text, channel) { act('say', channel === undefined ? {to: 'server', text: String(text)} : {to: 'channel', channel: id(channel), text: String(text)}); },
                    tell: function (person, text) { act('say', {to: 'person', who: id(person), text: String(text)}); },
                    sounds: function () { return call('state').sounds; },
                    play: function (sound, channel) { act('sound', {id: id(sound), channel: id(channel)}); },
                    poke: function (person, text) { act('poke', {who: id(person), text: String(text)}); },
                    warn: function (person, text) { act('warn', {who: id(person), text: String(text)}); },
                    move: function (person, channel) { act('move', {who: id(person), channel: id(channel)}); },
                    kick: function (person, reason) { act('kick', {who: id(person), reason: String(reason || '')}); },
                    ban: function (person, minutes, reason) { act('ban', {who: id(person), minutes: minutes | 0, reason: String(reason || '')}); },
                    give: function (person, group, minutes) { act('group', {who: id(person), group: id(group), on: true, minutes: minutes | 0}); },
                    take: function (person, group) { act('group', {who: id(person), group: id(group), on: false}); },
                    room: function (person, name, parent) { act('channel', {name: String(name), parent: id(parent) | 0, temporary: true, 'with': id(person)}); },
                    edit: function (channel, changes) { var m = {}; for (var k in changes) { m[k] = changes[k]; } m.channel = id(channel); act('channel', m); },
                    act: function (message) { return call('act', message); }
                });
            })(__ask);
            var memory = (function (ask) {
                return Object.freeze({
                    get: function (name, otherwise) { var v = JSON.parse(ask('get', JSON.stringify({name: String(name)}))); return v === null ? otherwise : JSON.parse(v); },
                    set: function (name, value) { ask('set', JSON.stringify({name: String(name), value: JSON.stringify(value === undefined ? null : value)})); }
                });
            })(__ask);
            var wait = (function (ask) { return function (seconds) { ask('wait', JSON.stringify({seconds: +seconds})); }; })(__ask);
            var log = (function (ask) { return function (text) { ask('log', JSON.stringify({text: String(text)})); }; })(__ask);
            delete this.__ask;
            """;

    private static final ContextFactory FACTORY = new ContextFactory() {
        @Override
        protected Context makeContext() {
            Context c = super.makeContext();
            c.setInterpretedMode(true);
            c.setLanguageVersion(Context.VERSION_ES6);
            c.setInstructionObserverThreshold(20_000);
            c.setMaximumInterpreterStackDepth(500);
            c.setClassShutter(name -> false);
            return c;
        }

        @Override
        protected void observeInstructionCount(Context c, int count) {
            if (System.nanoTime() > ((long[]) c.getThreadLocal(TIME))[0]) {
                throw new Late("The script computed longer than " + SECONDS + " seconds.");
            }
        }
    };

    /** Ends a script at once: it cannot catch this, as it is an error of Java. */
    private static final class Late extends Error {
        private static final long serialVersionUID = 1L;

        Late(String why) {
            super(why, null, false, false);
        }
    }

    private Script() {}

    static void run(String code, Rules.Run run) {
        try (Context c = FACTORY.enterContext()) {
            long[] end = {System.nanoTime() + SECONDS * 1_000_000_000L};
            c.putThreadLocal(TIME, end);
            ScriptableObject scope = c.initSafeStandardObjects();
            BaseFunction ask = new BaseFunction() {
                private static final long serialVersionUID = 1L;

                @Override
                public Object call(Context cx, Scriptable s, Scriptable self, Object[] a) {
                    long begun = System.nanoTime();
                    try {
                        return answer(run, Context.toString(a[0]), JSON.readTree(Context.toString(a[1])));
                    } catch (Rules.Failed e) {
                        throw ScriptRuntime.constructError("Error", e.getMessage());
                    } catch (Rules.Stop e) {
                        throw new Late("");
                    } finally {
                        end[0] += System.nanoTime() - begun; // only its own time counts
                    }
                }
            };
            ScriptableObject.putProperty(scope, "__ask", ask);
            c.evaluateString(scope, START, "start", 1, null);
            c.evaluateString(scope, code, "script", 1, null);
        } catch (RhinoException e) {
            java.util.regex.Matcher line = java.util.regex.Pattern.compile("script:(\\d+)").matcher(e.getScriptStackTrace()); // the nearest line of the user
            throw new Rules.Failed((line.find() ? "Line " + line.group(1) + ": " : "script".equals(e.sourceName()) ? "Line " + e.lineNumber() + ": " : "") + e.details().replaceFirst("^Error: ", ""));
        } catch (Late e) {
            if (!e.getMessage().isEmpty()) {
                throw new Rules.Failed(e.getMessage());
            }
        }
    }

    private static String answer(Rules.Run run, String kind, JsonNode m) {
        return switch (kind) {
            case "event" -> JSON.writeValueAsString(run.facts());
            case "people" -> JSON.writeValueAsString(run.people());
            case "state" -> run.look();
            case "act" -> JSON.writeValueAsString(run.act(m));
            case "get" -> JSON.writeValueAsString(run.memory().get(m.path("name").asString("")));
            case "set" -> {
                run.step();
                run.remember(m.path("name").asString(""), m.path("value").asString("null"));
                yield "null";
            }
            case "log" -> {
                run.step();
                run.say(m.path("text").asString(""));
                yield "null";
            }
            case "wait" -> {
                run.pause(m.path("seconds").asDouble(0));
                yield "null";
            }
            default -> JSON.writeValueAsString(new TreeMap<>(Map.of("problem", List.of(kind))));
        };
    }
}
