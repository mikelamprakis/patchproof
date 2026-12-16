package dev.patchproof.ecosystem;

import dev.patchproof.inventory.ParsedModule;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.toml.TomlMapper;

/** Reads uv.lock, poetry.lock and the resolved requirements that "uv pip compile" and pip-tools write. */
final class PythonLocks {

    private static final TomlMapper TOML = TomlMapper.builder().build();
    private static final Pattern RESOLVED = Pattern.compile("([A-Za-z0-9][A-Za-z0-9._-]*)(?:\\[[^\\]]*\\])?==([^\\s;\\\\]+).*");
    private static final Pattern COMMENT = Pattern.compile("\\s+#\\s*(via\\b)?\\s*(.*)");

    private PythonLocks() {}

    static JsonNode toml(String text) {
        return TOML.readTree(text);
    }

    // --- uv.lock -------------------------------------------------------------------------------------------------

    static List<ParsedModule> uv(String lock) {
        DependencyGraph graph = new DependencyGraph();
        Map<String, List<String>> versions = new LinkedHashMap<>();
        List<JsonNode> projects = new ArrayList<>();
        for (JsonNode p : toml(lock).path("package")) {
            if (uvFolder(p) != null) projects.add(p);
            else versions.computeIfAbsent(p.path("name").asString(), k -> new ArrayList<>()).add(p.path("version").asString(""));
        }
        Map<String, String> scopes = new LinkedHashMap<>();
        Map<JsonNode, Set<String>> direct = new LinkedHashMap<>();
        Map<String, Set<String>> edges = new LinkedHashMap<>();
        for (JsonNode p : toml(lock).path("package")) {
            if (uvFolder(p) != null) continue;
            Set<String> to = edges.computeIfAbsent(id(p), k -> new LinkedHashSet<>());
            to.addAll(uvIds(p.path("dependencies"), versions));
            p.path("optional-dependencies").forEach(g -> to.addAll(uvIds(g, versions)));
        }
        for (JsonNode p : projects) {
            Set<String> prod = uvIds(p.path("dependencies"), versions);
            Set<String> optional = new LinkedHashSet<>();
            p.path("optional-dependencies").forEach(g -> optional.addAll(uvIds(g, versions)));
            Set<String> dev = new LinkedHashSet<>();
            p.path("dev-dependencies").forEach(g -> dev.addAll(uvIds(g, versions)));
            spread(prod, "prod", edges, scopes);
            spread(optional, "optional", edges, scopes);
            spread(dev, "dev", edges, scopes);
            Set<String> all = new LinkedHashSet<>(prod);
            all.addAll(optional);
            all.addAll(dev);
            direct.put(p, all);
        }
        versions.forEach((name, list) -> list.stream().filter(v -> !v.isEmpty()).forEach(v -> {
            String scope = scopes.getOrDefault(name + "@" + v, "prod");
            graph.node(name + "@" + v, name, v, scope, scope.equals("optional"));
        }));
        edges.forEach((from, to) -> to.forEach(t -> graph.edge(from, t)));
        List<ParsedModule> out = new ArrayList<>();
        direct.forEach((p, ids) -> out.add(graph.module(id(p), ids, projects.size() == 1)));
        return out;
    }

    /** The folder of a project or workspace member in uv.lock; null for installed packages. */
    static String uvFolder(JsonNode p) {
        for (String kind : List.of("virtual", "editable")) {
            if (p.path("source").hasNonNull(kind)) return p.path("source").get(kind).asString();
        }
        return null;
    }

    private static String id(JsonNode p) {
        String version = p.path("version").asString("");
        return p.path("name").asString() + (version.isEmpty() ? "" : "@" + version);
    }

    /** Without a version, the lockfile has only one version of that package. */
    private static Set<String> uvIds(JsonNode dependencies, Map<String, List<String>> versions) {
        Set<String> out = new LinkedHashSet<>();
        for (JsonNode d : dependencies) {
            String name = d.path("name").asString("");
            if (d.hasNonNull("version")) out.add(name + "@" + d.get("version").asString());
            else versions.getOrDefault(name, List.of()).forEach(v -> out.add(name + "@" + v));
        }
        return out;
    }

    /** The first scope wins, so call with the most important one first. */
    private static void spread(Set<String> from, String scope, Map<String, Set<String>> edges, Map<String, String> scopes) {
        for (String id : from) {
            if (scopes.putIfAbsent(id, scope) == null) spread(edges.getOrDefault(id, Set.of()), scope, edges, scopes);
        }
    }

    // --- poetry.lock ---------------------------------------------------------------------------------------------

    static List<ParsedModule> poetry(String lock, JsonNode pyproject) {
        DependencyGraph graph = new DependencyGraph();
        Map<String, List<String>> ids = new LinkedHashMap<>();
        JsonNode packages = toml(lock).path("package");
        for (JsonNode p : packages) {
            String name = PythonRequirement.normalise(p.path("name").asString());
            String version = p.path("version").asString("");
            List<String> groups = new ArrayList<>();
            p.path("groups").forEach(g -> groups.add(g.asString()));
            boolean dev = groups.isEmpty() ? p.path("category").asString("main").equals("dev") : !groups.contains("main");
            boolean optional = p.path("optional").asBoolean(false);
            graph.node(name + "@" + version, name, version, dev ? "dev" : optional ? "optional" : "prod", optional);
            ids.computeIfAbsent(name, k -> new ArrayList<>()).add(name + "@" + version);
        }
        for (JsonNode p : packages) {
            String from = PythonRequirement.normalise(p.path("name").asString()) + "@" + p.path("version").asString("");
            p.path("dependencies").propertyNames().forEach(d ->
                    ids.getOrDefault(PythonRequirement.normalise(d), List.of()).forEach(to -> graph.edge(from, to)));
        }
        Set<String> direct = new LinkedHashSet<>();
        for (String name : declared(pyproject)) direct.addAll(ids.getOrDefault(name, List.of()));
        JsonNode project = pyproject.path("project").has("name") ? pyproject.path("project") : pyproject.path("tool").path("poetry");
        String version = project.path("version").asString("");
        return List.of(graph.module(project.path("name").asString("project") + (version.isEmpty() ? "" : "@" + version), direct, true));
    }

    /** Requirement strings in the standard places of pyproject.toml. */
    static List<String> requirements(JsonNode pyproject) {
        List<String> out = new ArrayList<>();
        List<JsonNode> lists = new ArrayList<>();
        lists.add(pyproject.path("project").path("dependencies"));
        pyproject.path("project").path("optional-dependencies").forEach(lists::add);
        pyproject.path("dependency-groups").forEach(lists::add);
        lists.add(pyproject.path("tool").path("uv").path("dev-dependencies"));
        for (JsonNode list : lists) {
            for (JsonNode r : list) if (r.isString()) out.add(r.asString());
        }
        return out;
    }

    private static Set<String> declared(JsonNode pyproject) {
        Set<String> out = new LinkedHashSet<>();
        for (String r : requirements(pyproject)) if (PythonRequirement.name(r) != null) out.add(PythonRequirement.name(r));
        JsonNode poetry = pyproject.path("tool").path("poetry");
        poetry.path("dependencies").propertyNames().forEach(n -> out.add(PythonRequirement.normalise(n)));
        poetry.path("dev-dependencies").propertyNames().forEach(n -> out.add(PythonRequirement.normalise(n)));
        poetry.path("group").forEach(g -> g.path("dependencies").propertyNames().forEach(n -> out.add(PythonRequirement.normalise(n))));
        return out;
    }

    // --- resolved requirements -----------------------------------------------------------------------------------

    /** Each pin is followed by "# via" comments that name what requires it. */
    static ParsedModule requirements(String file, String resolved) {
        String scope = devFile(file) ? "dev" : "prod";
        DependencyGraph graph = new DependencyGraph();
        Map<String, List<String>> ids = new LinkedHashMap<>();
        Map<String, List<String>> parents = new LinkedHashMap<>();
        String current = null;
        for (String line : resolved.split("\\R")) {
            Matcher pin = RESOLVED.matcher(line);
            Matcher comment = COMMENT.matcher(line);
            if (pin.matches()) {
                String name = PythonRequirement.normalise(pin.group(1));
                current = name + "@" + pin.group(2);
                graph.node(current, name, pin.group(2), scope, false);
                ids.computeIfAbsent(name, k -> new ArrayList<>()).add(current);
                parents.put(current, new ArrayList<>());
                int inline = line.indexOf("# via ");
                if (inline > 0) parents.get(current).addAll(List.of(line.substring(inline + 6).split(",\\s*")));
            } else if (current != null && comment.matches()) {
                if (!comment.group(2).isBlank()) parents.get(current).addAll(List.of(comment.group(2).strip().split(",\\s*")));
            } else if (!line.isBlank() && !line.startsWith(" ")) {
                current = null;
            }
        }
        Set<String> direct = new LinkedHashSet<>();
        parents.forEach((id, by) -> {
            boolean required = false;
            for (String parent : by) {
                for (String from : ids.getOrDefault(PythonRequirement.normalise(parent), List.of())) {
                    graph.edge(from, id);
                    required = true;
                }
                if (parent.startsWith("-r ") || parent.contains("(")) direct.add(id);
            }
            if (!required) direct.add(id);
        });
        return graph.module(file, direct, true);
    }

    static boolean devFile(String file) {
        return file.matches("(?i).*(dev|test|ci|lint|doc).*");
    }
}
