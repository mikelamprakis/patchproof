package dev.patchproof.ecosystem;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Picks the lines that explain a failure from the output of npm, test runners and Python tools. Plain text only. */
final class LogExcerpt {

    private static final Pattern ANSI = Pattern.compile("\u001B\\[[0-9;?]*[A-Za-z]");
    private static final Pattern RELEVANT = Pattern.compile("(?i)(\\berrors?\\b|\\w+(error|exception)\\b|\\bfail(ed|ure|ing)?\\b|not ok|✖|✗|×"
            + "|cannot find|no module named|^e\\s{2,}|file \".+\", line \\d+|\\bat .*[\\w-]+\\.(js|ts|tsx|jsx|mjs|cjs):\\d+|because .* depends on|^\\S+\\.py:\\d+: )");
    private static final Pattern PYTEST_REASON = Pattern.compile("^E\\s{2,}\\S");
    private static final Pattern NOISE = Pattern.compile("(?i)(\\b0 (errors?|fail(ed|ures?)?)\\b|\\bfail(ed)? 0\\b|complete log of this run|debug-\\d+\\.log"
            + "|node_modules/|node:internal|site-packages/|^\\$ |^[=_!]{4,}.*[=_!]{4,}$|^collected \\d+ )");
    private static final int MAX_LINES = 25;
    private static final int MAX_LINE = 300;

    private LogExcerpt() {}

    static List<String> of(List<String> log) {
        List<String> lines = log.stream().map(l -> ANSI.matcher(l).replaceAll("").stripTrailing()).filter(l -> !l.isBlank()).toList();
        List<String> out = new ArrayList<>();
        for (String l : lines) {
            boolean useful = PYTEST_REASON.matcher(l).find() || (RELEVANT.matcher(l).find() && !NOISE.matcher(l).find());
            if (useful && !out.contains(shorten(l))) out.add(shorten(l));
            if (out.size() >= MAX_LINES) break;
        }
        if (out.isEmpty()) lines.stream().skip(Math.max(0, lines.size() - 15)).map(LogExcerpt::shorten).forEach(out::add);
        return out;
    }

    private static String shorten(String l) {
        return l.length() > MAX_LINE ? l.substring(0, MAX_LINE) + "…" : l;
    }
}
