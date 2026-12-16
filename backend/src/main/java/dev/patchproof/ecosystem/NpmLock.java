package dev.patchproof.ecosystem;

import dev.patchproof.inventory.ParsedModule;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * An npm lockfile (version 2 or 3). Its keys are folders: "" is the project, "packages/api" a workspace and
 * "node_modules/a/node_modules/b" an installed package, found by the same upward search Node.js does.
 */
final class NpmLock {

    static final List<String> SECTIONS = List.of("dependencies", "devDependencies", "optionalDependencies");

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String MODULES = "node_modules/";

    private final Map<String, JsonNode> packages = new LinkedHashMap<>();

    NpmLock(String text) {
        JsonNode root = JSON.readTree(text);
        if (!root.path("packages").isObject()) {
            throw new IllegalArgumentException("The npm lockfile is in an old format (lockfileVersion "
                    + root.path("lockfileVersion").asInt(1) + "). Run npm install with npm 7 or newer and commit the result.");
        }
        root.get("packages").properties().forEach(e -> packages.put(e.getKey(), e.getValue()));
    }

    /** The project and its workspaces, as folders. */
    List<String> projects() {
        return packages.keySet().stream().filter(k -> !k.startsWith(MODULES) && !k.contains("/" + MODULES)).toList();
    }

    JsonNode get(String folder) {
        return packages.get(folder);
    }

    /** The folder a dependency resolves to; null when it is not installed or is one of the workspaces. */
    String resolve(String from, String dependency) {
        for (String dir = from; ; dir = dir.contains("/") ? dir.substring(0, dir.lastIndexOf('/')) : "") {
            String candidate = (dir.isEmpty() ? "" : dir + "/") + MODULES + dependency;
            JsonNode found = packages.get(candidate);
            if (found != null) return found.path("link").asBoolean(false) ? null : candidate;
            if (dir.isEmpty()) return null;
        }
    }

    /** The real package name, which differs from the folder for aliases ("a": "npm:b@1"). */
    String name(String folder) {
        String name = packages.get(folder).path("name").asString("");
        return name.isEmpty() ? folder.substring(folder.lastIndexOf(MODULES) + MODULES.length()) : name;
    }

    String version(String folder) {
        return packages.get(folder).path("version").asString("");
    }

    boolean contains(String name, String version) {
        return packages.keySet().stream().filter(k -> k.contains(MODULES)).anyMatch(k -> version(k).equals(version) && name(k).equals(name));
    }

    /** The installed packages (folders) that require a copy of this exact package version. */
    List<String> requirers(String name, String version) {
        return packages.keySet().stream().filter(k -> k.contains(MODULES)).filter(k -> requires(k, List.of("dependencies", "optionalDependencies", "peerDependencies"))
                .stream().anyMatch(to -> name(to).equals(name) && version(to).equals(version))).toList();
    }

    /** Whether several versions of a package are installed. */
    boolean several(String name) {
        return packages.keySet().stream().filter(k -> k.contains(MODULES) && name(k).equals(name)).map(this::version).distinct().count() > 1;
    }

    List<ParsedModule> modules() {
        DependencyGraph graph = new DependencyGraph();
        for (var e : packages.entrySet()) {
            JsonNode p = e.getValue();
            if (!e.getKey().contains(MODULES) || p.path("link").asBoolean(false) || version(e.getKey()).isEmpty()) continue;
            boolean optional = p.path("optional").asBoolean(false);
            String scope = p.path("dev").asBoolean(false) || p.path("devOptional").asBoolean(false) ? "dev" : optional ? "optional" : "prod";
            graph.node(e.getKey(), name(e.getKey()), version(e.getKey()), scope, optional);
            for (String to : requires(e.getKey(), List.of("dependencies", "optionalDependencies", "peerDependencies"))) graph.edge(e.getKey(), to);
        }
        List<ParsedModule> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        List<String> projects = projects();
        for (String folder : projects) {
            JsonNode p = packages.get(folder);
            String name = p.path("name").asString(folder.isEmpty() ? "project" : folder);
            String version = p.path("version").asString("");
            String coordinates = version.isEmpty() ? name : name + "@" + version;
            if (!seen.add(coordinates)) coordinates = folder + " " + coordinates;
            out.add(graph.module(coordinates, requires(folder, List.of("dependencies", "devDependencies", "optionalDependencies", "peerDependencies")),
                    projects.size() == 1));
        }
        if (projects.size() > 1) {
            // With workspaces, what no workspace requires is listed under the root.
            Set<String> reached = new LinkedHashSet<>();
            out.forEach(m -> m.packages().forEach(p -> reached.add(p.name() + "@" + p.version())));
            ParsedModule root = out.getFirst();
            List<dev.patchproof.inventory.ParsedPackage> all = new ArrayList<>(root.packages());
            graph.module(root.coordinates(), Set.of(), true).packages().stream()
                    .filter(p -> !reached.contains(p.name() + "@" + p.version())).forEach(all::add);
            out.set(0, new ParsedModule(root.coordinates(), all));
        }
        return out;
    }

    private Set<String> requires(String folder, List<String> sections) {
        Set<String> out = new LinkedHashSet<>();
        for (String section : sections) {
            packages.get(folder).path(section).propertyNames().forEach(d -> {
                String to = resolve(folder, d);
                if (to != null) out.add(to);
            });
        }
        return out;
    }
}
