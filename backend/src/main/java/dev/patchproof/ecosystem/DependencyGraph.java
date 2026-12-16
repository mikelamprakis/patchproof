package dev.patchproof.ecosystem;

import dev.patchproof.inventory.ParsedModule;
import dev.patchproof.inventory.ParsedPackage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Resolved packages and who requires whom. Turns into a module with the shortest path to every package. */
final class DependencyGraph {

    private record Node(String name, String version, String scope, boolean optional) {}

    private final Map<String, Node> nodes = new LinkedHashMap<>();
    private final Map<String, Set<String>> requires = new HashMap<>();

    void node(String id, String name, String version, String scope, boolean optional) {
        nodes.put(id, new Node(name, version, scope, optional));
    }

    void edge(String from, String to) {
        requires.computeIfAbsent(from, k -> new LinkedHashSet<>()).add(to);
    }

    boolean has(String id) {
        return nodes.containsKey(id);
    }

    /** everything: also list packages that no path leads to, so that nothing installed goes unchecked. */
    ParsedModule module(String coordinates, Set<String> direct, boolean everything) {
        Map<String, List<String>> paths = new LinkedHashMap<>();
        ArrayDeque<String> queue = new ArrayDeque<>();
        for (String id : direct) {
            if (nodes.containsKey(id) && paths.putIfAbsent(id, List.of(coordinates, label(id))) == null) queue.add(id);
        }
        while (!queue.isEmpty()) {
            String id = queue.poll();
            for (String next : requires.getOrDefault(id, Set.of())) {
                if (!nodes.containsKey(next) || paths.containsKey(next)) continue;
                List<String> path = new ArrayList<>(paths.get(id));
                path.add(label(next));
                paths.put(next, List.copyOf(path));
                queue.add(next);
            }
        }
        if (everything) nodes.keySet().forEach(id -> paths.putIfAbsent(id, List.of(coordinates, label(id))));
        List<ParsedPackage> packages = new ArrayList<>();
        paths.forEach((id, path) -> {
            Node n = nodes.get(id);
            packages.add(new ParsedPackage(n.name(), n.version(), n.scope(), "package", "", n.optional(), direct.contains(id),
                    path.size() - 1, path));
        });
        return new ParsedModule(coordinates, packages);
    }

    private String label(String id) {
        return nodes.get(id).name() + "@" + nodes.get(id).version();
    }
}
