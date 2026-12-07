package dev.patchproof.inventory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Parses the per-module JSON written by {@code mvn dependency:tree -DoutputType=json} (maven-dependency-plugin
 * 3.7+). Each module file has the module itself as root and its resolved dependencies as nested children.
 *
 * <p>Modules of the same reactor build appear as dependencies of each other; they are kept in paths but are not
 * recorded as packages, because they are not published artifacts that advisories can match.
 */
@Component
public class MavenTreeParser {

    public static final String ECOSYSTEM = "Maven";
    private static final int MAX_DEPTH = 64;

    public record ParsedPackage(String name, String version, String scope, String type, String classifier,
                                boolean optional, boolean direct, int depth, List<String> path) {}

    public record ParsedModule(String coordinates, List<ParsedPackage> packages) {}

    public List<ParsedModule> parse(List<JsonNode> moduleTrees) {
        if (moduleTrees == null || moduleTrees.isEmpty()) {
            throw new InvalidInventoryException("modules must contain at least one dependency tree");
        }
        Set<String> reactor = new HashSet<>();
        for (JsonNode root : moduleTrees) {
            reactor.add(ga(root));
        }
        List<ParsedModule> modules = new ArrayList<>();
        Set<String> seenModules = new HashSet<>();
        for (JsonNode root : moduleTrees) {
            String coords = gav(root);
            if (!seenModules.add(coords)) {
                throw new InvalidInventoryException("duplicate module " + coords);
            }
            List<ParsedPackage> packages = new ArrayList<>();
            walk(root, List.of(coords), 0, reactor, packages);
            modules.add(new ParsedModule(coords, packages));
        }
        return modules;
    }

    private void walk(JsonNode node, List<String> path, int depth, Set<String> reactor, List<ParsedPackage> out) {
        if (depth > MAX_DEPTH) {
            throw new InvalidInventoryException("dependency tree deeper than " + MAX_DEPTH);
        }
        JsonNode children = node.path("children");
        if (!children.isArray()) return;
        for (JsonNode child : children) {
            String coords = gav(child);
            List<String> childPath = new ArrayList<>(path);
            childPath.add(coords);
            if (!reactor.contains(ga(child))) {
                out.add(new ParsedPackage(
                        ga(child),
                        text(child, "version"),
                        orDefault(text(child, "scope"), "compile"),
                        orDefault(text(child, "type"), "jar"),
                        text(child, "classifier"),
                        Boolean.parseBoolean(text(child, "optional")),
                        depth == 0,
                        depth + 1,
                        List.copyOf(childPath)));
            }
            walk(child, childPath, depth + 1, reactor, out);
        }
    }

    private static String ga(JsonNode n) {
        return required(n, "groupId") + ":" + required(n, "artifactId");
    }

    private static String gav(JsonNode n) {
        return ga(n) + ":" + required(n, "version");
    }

    private static String required(JsonNode n, String field) {
        String v = text(n, field);
        if (v.isBlank()) {
            throw new InvalidInventoryException("dependency node is missing " + field);
        }
        return v;
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? "" : v.asString().trim();
    }

    private static String orDefault(String v, String def) {
        return v.isEmpty() ? def : v;
    }
}
