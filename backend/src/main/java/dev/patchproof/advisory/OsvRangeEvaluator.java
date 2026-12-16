package dev.patchproof.advisory;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * Evaluates an OSV {@code affected} entry against a package version, following the OSV schema's range
 * algorithm. Versions are ordered by the rules of the entry's own ecosystem ({@link VersionScheme}).
 */
public final class OsvRangeEvaluator {

    private OsvRangeEvaluator() {}

    private record Event(String kind, String version) {}

    public static boolean affects(JsonNode affected, String version) {
        for (JsonNode v : affected.path("versions")) {
            if (v.asString().equals(version)) return true;
        }
        for (JsonNode range : affected.path("ranges")) {
            if (isOrdered(range) && rangeAffects(events(range, scheme(affected)), version, scheme(affected))) return true;
        }
        return false;
    }

    /**
     * Fixed versions that close the specific range(s) containing {@code version}: the upgrade targets that
     * apply to this release line. Empty when the advisory announces no fix for it.
     */
    public static List<String> applicableFixes(JsonNode affected, String version) {
        Set<String> fixes = new LinkedHashSet<>();
        VersionScheme scheme = scheme(affected);
        for (JsonNode range : affected.path("ranges")) {
            if (!isOrdered(range)) continue;
            List<Event> events = events(range, scheme);
            if (!rangeAffects(events, version, scheme)) continue;
            events.stream()
                    .filter(e -> e.kind().equals("fixed") && scheme.compare(e.version(), version) > 0)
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

    private static VersionScheme scheme(JsonNode affected) {
        return VersionScheme.of(affected.path("package").path("ecosystem").asString(""));
    }

    private static boolean rangeAffects(List<Event> events, String version, VersionScheme scheme) {
        boolean affected = false;
        for (Event e : events) {
            switch (e.kind()) {
                case "introduced" -> {
                    if (e.version().equals("0") || scheme.compare(version, e.version()) >= 0) {
                        affected = true;
                    }
                }
                case "fixed" -> {
                    if (scheme.compare(version, e.version()) >= 0) affected = false;
                }
                case "last_affected" -> {
                    if (scheme.compare(version, e.version()) > 0) affected = false;
                }
                default -> { }
            }
        }
        return affected;
    }

    private static List<Event> events(JsonNode range, VersionScheme scheme) {
        List<Event> events = new ArrayList<>();
        for (JsonNode e : range.path("events")) {
            for (String kind : List.of("introduced", "fixed", "last_affected", "limit")) {
                if (e.has(kind)) events.add(new Event(kind, e.get(kind).asString()));
            }
        }
        // "0" means "from the very first version", whatever the ecosystem.
        events.sort((a, b) -> a.version().equals("0") || b.version().equals("0")
                ? Boolean.compare(b.version().equals("0"), a.version().equals("0")) : scheme.compare(a.version(), b.version()));
        return events;
    }
}
