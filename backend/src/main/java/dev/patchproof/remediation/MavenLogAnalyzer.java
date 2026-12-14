package dev.patchproof.remediation;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extracts the failed stage and the relevant error lines from Maven output. Logs are untrusted input: the excerpt
 * is plain text that is displayed, never interpreted.
 */
public final class MavenLogAnalyzer {

    private static final Pattern FAILED_GOAL = Pattern.compile(
            "\\[ERROR] Failed to execute goal ([\\w.-]+):([\\w.-]+):[^:]+:([\\w-]+) \\(([^)]*)\\)(?: on project ([\\w.-]+))?");
    private static final Pattern FAILED_TEST = Pattern.compile("\\[ERROR] (?:Tests run:.*<<< FAILURE!|  ?\\S+\\.\\S+:\\d+ .*)");
    private static final int MAX_LINES = 25;
    private static final int MAX_LINE = 300;

    private MavenLogAnalyzer() {}

    public record Analysis(String failedStage, String failedModule, List<String> excerpt) {}

    public static Analysis analyze(List<String> log) {
        String stage = null;
        String module = null;
        for (String line : log) {
            Matcher m = FAILED_GOAL.matcher(line);
            if (m.find()) {
                stage = stageOf(m.group(2), m.group(3));
                module = m.group(5);
                break;
            }
        }
        if (stage == null && log.stream().anyMatch(l -> l.contains("Could not resolve dependencies")
                || l.contains("Non-resolvable"))) {
            stage = "dependency-resolution";
        }
        List<String> excerpt = new ArrayList<>();
        for (String line : log) {
            String l = line.strip();
            if (!l.startsWith("[ERROR]")) continue;
            if (l.equals("[ERROR]") || l.contains("-> [Help") || l.contains("re-run Maven") || l.contains("For more information")
                    || l.contains("http://cwiki.apache.org") || l.contains("After correcting the problems")
                    || l.contains("-X switch") || l.contains("mvn <args>") || l.contains("-e switch")) continue;
            excerpt.add(l.length() > MAX_LINE ? l.substring(0, MAX_LINE) + "…" : l);
            if (excerpt.size() >= MAX_LINES) break;
        }
        if (stage == null && excerpt.stream().anyMatch(l -> FAILED_TEST.matcher(l).matches())) stage = "test";
        return new Analysis(stage, module, excerpt.stream().distinct().toList());
    }

    /** Maps a plugin goal to the lifecycle stage people recognise. */
    static String stageOf(String plugin, String goal) {
        if (plugin.contains("compiler")) return goal.equals("testCompile") ? "test-compile" : "compile";
        if (plugin.contains("surefire")) return "test";
        if (plugin.contains("failsafe")) return "integration-test";
        if (plugin.contains("enforcer")) return "validate";
        if (plugin.contains("jar") || plugin.contains("assembly") || plugin.contains("shade")) return "package";
        return plugin.replace("maven-", "").replace("-plugin", "") + ":" + goal;
    }
}
