package dev.patchproof.advisory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.apache.maven.artifact.versioning.ComparableVersion;
import tools.jackson.databind.JsonNode;

/**
 * Evaluates an OSV {@code affected} entry against a package version, following the OSV schema's range
 * algorithm. Versions are ordered with Maven's own {@link ComparableVersion}; npm and PyPI will get their own
 * comparators when those adapters land.
 */
public final class OsvRangeEvaluator {

    private OsvRangeEvaluator() {}

    private record Event(String kind, String version) {}

    public static boolean affects(JsonNode affected, String version) {
        for (JsonNode v : affected.path("versions")) {
            if (v.asString().equals(version)) return true;
        }
        for (JsonNode range : affected.path("ranges")) {
            if (isOrdered(range) && rangeAffects(events(range), version)) return true;
        }
        return false;
    }

    /**
     * Fixed versions that close the specific range(s) containing {@code version}: the upgrade targets that
     * apply to this release line. Empty when the advisory announces no fix for it.
     */
    public static List<String> applicableFixes(JsonNode affected, String version) {
        Set<String> fixes = new LinkedHashSet<>();
        for (JsonNode range : affected.path("ranges")) {
            if (!isOrdered(range)) continue;
            List<Event> events = events(range);
            if (!rangeAffects(events, version)) continue;
            ComparableVersion v = new ComparableVersion(version);
            events.stream()
                    .filter(e -> e.kind().equals("fixed") && new ComparableVersion(e.version()).compareTo(v) > 0)
                    .findFirst()
                    .ifPresent(e -> fixes.add(e.version()));
        }
        return List.copyOf(fixes);
    }

    /** Every fixed version listed for the package, across all ranges. */
    public static List<String> allFixes(JsonNode affected) {
        Set<String> fixes = new LinkedHashSet<>();
        for (JsonNode range : affected.path("ranges")) {
            for (JsonNode e : range.path("events")) {
                if (e.has("fixed")) fixes.add(e.get("fixed").asString());
            }
        }
        return List.copyOf(fixes);
    }

    private static boolean isOrdered(JsonNode range) {
        String type = range.path("type").asString("");
        return type.equals("ECOSYSTEM") || type.equals("SEMVER");
    }

    private static boolean rangeAffects(List<Event> events, String version) {
        ComparableVersion v = new ComparableVersion(version);
        boolean affected = false;
        for (Event e : events) {
            switch (e.kind()) {
                case "introduced" -> {
                    if (e.version().equals("0") || v.compareTo(new ComparableVersion(e.version())) >= 0) {
                        affected = true;
                    }
                }
                case "fixed" -> {
                    if (v.compareTo(new ComparableVersion(e.version())) >= 0) affected = false;
                }
                case "last_affected" -> {
                    if (v.compareTo(new ComparableVersion(e.version())) > 0) affected = false;
                }
                default -> { }
            }
        }
        return affected;
    }

    private static List<Event> events(JsonNode range) {
        List<Event> events = new ArrayList<>();
        for (JsonNode e : range.path("events")) {
            for (String kind : List.of("introduced", "fixed", "last_affected", "limit")) {
                if (e.has(kind)) events.add(new Event(kind, e.get(kind).asString()));
            }
        }
        events.sort(Comparator.comparing((Event e) -> e.version().equals("0")
                ? new ComparableVersion("") : new ComparableVersion(e.version())));
        return events;
    }
}
