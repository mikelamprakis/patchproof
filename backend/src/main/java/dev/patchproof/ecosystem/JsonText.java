package dev.patchproof.ecosystem;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.json.JsonMapper;

/** Changes single values in JSON text and leaves the rest, formatting included, exactly as it was. */
final class JsonText {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern INDENT = Pattern.compile("\\{\\s*?\\n([ \\t]+)\"");

    private record Span(int start, int end) {}

    private JsonText() {}

    static String put(String text, String section, String key, String value) {
        return put(text, List.of(section, key), value);
    }

    /** Sets the string at a path, adding the objects on the way that are missing. */
    static String put(String text, List<String> path, String value) {
        Span existing = find(text, path, false);
        if (existing != null) return text.substring(0, existing.start()) + quote(value) + text.substring(existing.end());
        Matcher m = INDENT.matcher(text);
        String indent = m.find() ? m.group(1) : "  ";
        int depth = path.size() - 1;
        while (depth > 0 && find(text, path.subList(0, depth), true) == null) depth--;
        String entry = quote(path.getLast()) + ": " + quote(value);
        for (int i = path.size() - 2; i >= depth; i--) {
            entry = quote(path.get(i)) + ": {\n" + indent.repeat(i + 2) + entry + "\n" + indent.repeat(i + 1) + "}";
        }
        if (depth > 0) {
            int open = find(text, path.subList(0, depth), true).start() + 1;
            boolean empty = text.substring(open).stripLeading().startsWith("}");
            int rest = empty ? text.indexOf('}', open) : open;
            return text.substring(0, open) + "\n" + indent.repeat(depth + 1) + entry + (empty ? "\n" + indent.repeat(depth) : ",") + text.substring(rest);
        }
        int close = text.lastIndexOf('}');
        String before = text.substring(0, close).stripTrailing();
        return before + (before.endsWith("{") ? "" : ",") + "\n" + indent + entry + "\n" + text.substring(close);
    }

    private static String quote(String s) {
        return JSON.writeValueAsString(s);
    }

    /** The place of a value; for an object, start is its opening brace. */
    private static Span find(String text, List<String> path, boolean object) {
        Deque<String> at = new ArrayDeque<>();
        String name = null;
        try (JsonParser p = JSON.createParser(text)) {
            for (JsonToken t = p.nextToken(); t != null; t = p.nextToken()) {
                switch (t) {
                    case PROPERTY_NAME -> name = p.currentName();
                    case START_OBJECT, START_ARRAY -> {
                        at.addLast(name == null ? "" : name);
                        name = null;
                        if (object && t == JsonToken.START_OBJECT && matches(at, path, null)) {
                            int start = (int) p.currentTokenLocation().getCharOffset();
                            return new Span(start, start + 1);
                        }
                    }
                    case END_OBJECT, END_ARRAY -> {
                        at.removeLast();
                        name = null;
                    }
                    default -> {
                        if (!object && t == JsonToken.VALUE_STRING && matches(at, path, name)) {
                            int start = (int) p.currentTokenLocation().getCharOffset();
                            int end = start + 1;
                            while (text.charAt(end) != '"') end += text.charAt(end) == '\\' ? 2 : 1;
                            return new Span(start, end + 1);
                        }
                        name = null;
                    }
                }
            }
        }
        return null;
    }

    /** at starts with the root object's empty name. */
    private static boolean matches(Deque<String> at, List<String> path, String leaf) {
        List<String> full = new java.util.ArrayList<>(at);
        full.removeFirst();
        if (leaf != null) full.add(leaf);
        return full.equals(path);
    }
}
