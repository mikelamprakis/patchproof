package dev.patchproof.ecosystem;

import dev.patchproof.inventory.ProjectLocator;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** The supported ecosystems, and which of them a repository belongs to. */
@Component
public class Ecosystems {

    /** adapter is null when nothing supported was found; note then says what was seen. others: further projects. */
    public record Detection(EcosystemAdapter adapter, String dir, List<String> others, String note) {}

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

    /** The ecosystem of one folder. */
    public Optional<EcosystemAdapter> at(Path dir) {
        return adapters.stream().filter(a -> a.isProject(dir)).findFirst();
    }

    public String missing(Path dir) {
        return adapters.stream().map(a -> a.missing(dir)).filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    public String supported() {
        return adapters.stream().map(EcosystemAdapter::describe).collect(Collectors.joining(", "));
    }

    public Detection detect(Path repo) throws IOException {
        EcosystemAdapter chosen = null;
        String dir = null;
        List<String> others = new ArrayList<>();
        for (EcosystemAdapter a : adapters) {
            for (String d : ProjectLocator.find(repo, a::isProject)) {
                if (chosen == null) {
                    chosen = a;
                    dir = d;
                } else {
                    others.add((d.isEmpty() ? "the root" : d + "/") + " (" + a.ecosystem() + ")");
                }
            }
        }
        if (chosen != null) return new Detection(chosen, dir, others, null);
        for (String d : ProjectLocator.find(repo, p -> missing(p) != null)) {
            return new Detection(null, null, List.of(), (d.isEmpty() ? "" : "In " + d + "/: ") + missing(repo.resolve(d)));
        }
        return new Detection(null, null, List.of(), "No supported project found in the top " + ProjectLocator.MAX_DEPTH
                + " folder levels. Supported: " + supported() + ".");
    }
}
