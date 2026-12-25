package com.github.ozanaaslan.ts3jbridge.shadow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Just enough JSON for the messages of a server: maps, lists, text, numbers (as double), true, false and null. */
final class Json {

    private static final int DEEPEST = 20;

    private final String text;
    private int at;

    private Json(String text) {
        this.text = text;
    }

    /** @throws IllegalArgumentException if it is no object */
    @SuppressWarnings("unchecked")
    static Map<String, Object> read(String text) {
        Json j = new Json(text);
        try {
            Object v = j.value(0);
            j.space();
            if (v instanceof Map<?, ?> m && j.at == text.length()) {
                return (Map<String, Object>) m;
            }
        } catch (IndexOutOfBoundsException e) {
            // it ends too early
        }
        throw new IllegalArgumentException("This is no JSON object");
    }

    private void space() {
        while (at < text.length() && text.charAt(at) <= ' ') {
            at++;
        }
    }

    private boolean next(char c) {
        space();
        if (text.charAt(at) == c) {
            at++;
            return true;
        }
        return false;
    }

    private void must(char c) {
        if (!next(c)) {
            throw new IllegalArgumentException("Expected " + c + " at " + at);
        }
    }

    private Object value(int depth) {
        if (depth > DEEPEST) {
            throw new IllegalArgumentException("Too deep");
        }
        if (next('{')) {
            Map<String, Object> m = new LinkedHashMap<>();
            if (!next('}')) {
                do {
                    must('"');
                    String key = string();
                    must(':');
                    m.put(key, value(depth + 1));
                } while (next(','));
                must('}');
            }
            return m;
        }
        if (next('[')) {
            List<Object> l = new ArrayList<>();
            if (!next(']')) {
                do {
                    l.add(value(depth + 1));
                } while (next(','));
                must(']');
            }
            return l;
        }
        if (next('"')) {
            return string();
        }
        int from = at;
        while (at < text.length() && "+-.".indexOf(text.charAt(at)) >= 0 || at < text.length() && Character.isLetterOrDigit(text.charAt(at))) {
            at++;
        }
        String word = text.substring(from, at);
        return switch (word) {
            case "true" -> true;
            case "false" -> false;
            case "null" -> null;
            default -> Double.valueOf(word);
        };
    }

    private String string() {
        StringBuilder b = new StringBuilder();
        while (true) {
            char c = text.charAt(at++);
            if (c == '"') {
                return b.toString();
            }
            if (c != '\\') {
                b.append(c);
                continue;
            }
            c = text.charAt(at++);
            switch (c) {
                case 'n' -> b.append('\n');
                case 't' -> b.append('\t');
                case 'r' -> b.append('\r');
                case 'b' -> b.append('\b');
                case 'f' -> b.append('\f');
                case 'u' -> {
                    b.append((char) Integer.parseInt(text.substring(at, at + 4), 16));
                    at += 4;
                }
                default -> b.append(c);
            }
        }
    }

    /** Names and values in turns. */
    static String write(Object... pairs) {
        StringBuilder b = new StringBuilder("{");
        for (int i = 0; i < pairs.length; i += 2) {
            if (i > 0) {
                b.append(',');
            }
            quote(b, (String) pairs[i]);
            b.append(':');
            Object v = pairs[i + 1];
            if (v instanceof Number || v instanceof Boolean) {
                b.append(v);
            } else if (v instanceof List<?> l) {
                b.append('[');
                for (int k = 0; k < l.size(); k++) {
                    b.append(k > 0 ? "," : "");
                    quote(b, String.valueOf(l.get(k)));
                }
                b.append(']');
            } else {
                quote(b, String.valueOf(v));
            }
        }
        return b.append('}').toString();
    }

    private static void quote(StringBuilder b, String s) {
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') {
                b.append('\\').append(c);
            } else if (c < ' ') {
                b.append(String.format("\\u%04x", (int) c));
            } else {
                b.append(c);
            }
        }
        b.append('"');
    }

    // ---- reading, without surprises from a server that sends something else

    static String text(Map<String, Object> m, String key) {
        return m.get(key) instanceof String s ? s : "";
    }

    static int number(Map<String, Object> m, String key) {
        return m.get(key) instanceof Double d ? d.intValue() : 0;
    }

    static long big(Map<String, Object> m, String key) {
        return m.get(key) instanceof Double d ? d.longValue() : 0;
    }

    static boolean yes(Map<String, Object> m, String key) {
        return Boolean.TRUE.equals(m.get(key));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Map<String, Object> m, String key) {
        return m.get(key) instanceof Map<?, ?> x ? (Map<String, Object>) x : Map.of();
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> maps(Map<String, Object> m, String key) {
        return m.get(key) instanceof List<?> l ? l.stream().filter(x -> x instanceof Map).map(x -> (Map<String, Object>) x).toList() : List.of();
    }

    static List<Object> list(Map<String, Object> m, String key) {
        return m.get(key) instanceof List<?> l ? List.copyOf(l) : List.of();
    }
}
