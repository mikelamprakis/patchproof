package dev.patchproof.ecosystem;

import dev.patchproof.inventory.ProjectLocator;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** The supported ecosystems, and which of them a repository belongs to. */
@Component
public class Ecosystems {

    public record Found(String dir, EcosystemAdapter adapter) {}

    /** note: folders that look like a project but cannot be handled, and why; null when there are none. */
    public record Detection(List<Found> projects, String note) {}

    private final List<EcosystemAdapter> adapters;

    /** In order of preference, for folders and repositories that hold projects of several ecosystems. */
    public Ecosystems(List<EcosystemAdapter> adapters) {
        List<String> order = List.of("Maven", "npm", "PyPI");
        this.adapters = adapters.stream().sorted(java.util.Comparator.comparingInt(a -> order.indexOf(a.ecosystem()))).toList();
    }

    public EcosystemAdapter of(String ecosystem) {
        return adapters.stream().filter(a -> a.ecosystem().equals(ecosystem)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("unsupported ecosystem " + ecosystem));
    }

    /** The projects of one folder: for example a pom.xml and a package.json side by side. */
    public List<EcosystemAdapter> at(Path dir) {
        return adapters.stream().filter(a -> a.isProject(dir)).toList();
    }

    public String missing(Path dir) {
        return adapters.stream().map(a -> a.missing(dir)).filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    public String supported() {
        return adapters.stream().map(EcosystemAdapter::describe).collect(Collectors.joining(", "));
    }

    /** Every project in the repository, main project first. */
    public Detection detect(Path repo) throws IOException {
        List<Found> projects = new ArrayList<>();
        List<String> incomplete = new ArrayList<>();
        for (EcosystemAdapter a : adapters) {
            List<String> dirs = ProjectLocator.find(repo, a::isProject, a::standsAlone);
            dirs.forEach(d -> projects.add(new Found(d, a)));
            for (String d : ProjectLocator.find(repo, p -> a.missing(p) != null, p -> true)) {
                // Inside a project of the same kind it is a part of that project, such as an npm workspace.
                if (dev.patchproof.repository.Projects.isSample(d) || dirs.stream().anyMatch(p -> p.isEmpty() || d.startsWith(p + "/"))) continue;
                incomplete.add((d.isEmpty() ? "" : "In " + d + "/: ") + a.missing(repo.resolve(d)));
            }
        }
        if (projects.isEmpty() && incomplete.isEmpty()) {
            incomplete.add("No supported project found in the top " + ProjectLocator.MAX_DEPTH + " folder levels. Supported: " + supported() + ".");
        }
        return new Detection(projects, incomplete.isEmpty() ? null : incomplete.stream().limit(5).collect(Collectors.joining(" ")));
    }
}
