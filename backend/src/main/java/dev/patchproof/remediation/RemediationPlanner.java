package dev.patchproof.remediation;

import dev.patchproof.remediation.RemediationModel.Blocker;
import dev.patchproof.remediation.RemediationModel.Change;
import dev.patchproof.remediation.RemediationModel.Evidence;
import dev.patchproof.remediation.RemediationModel.FindingInfo;
import dev.patchproof.remediation.RemediationModel.Plan;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.maven.artifact.versioning.ComparableVersion;
import org.springframework.stereotype.Component;

/**
 * Decides, per vulnerable package version, which published release to move to and where in the build to make the
 * change, then applies it to a working copy.
 *
 * <ul>
 *   <li>Target: the lowest published, non-prerelease version that fixes every advisory with a fix for this
 *       release line (the highest of the advisories' minimal fixes), checked against the registry, and not itself
 *       affected by any known advisory (OSV is asked about the candidates; a version with advisories of its own is
 *       skipped for the next one up). When OSV is unreachable the minimal fix is used and the verifier decides.</li>
 *   <li>Advisories without a fixed version become blockers; they never block fixes for other advisories.</li>
 *   <li>Where: the declaration in the repository (literal, property, managed); otherwise a pin in the
 *       dependencyManagement of the pom the affected modules inherit from, naming the direct dependency that
 *       brings it in.</li>
 * </ul>
 */
@Component
public class RemediationPlanner {

    private static final Pattern PRERELEASE =
            Pattern.compile("(?i).*[.-](alpha|beta|rc|cr|m\\d+|milestone|snapshot|preview|ea)[.\\d-]*$");

    /** How many published versions above the minimal fix are screened for advisories of their own. */
    static final int CANDIDATES = 12;

    private final MavenRegistry registry;
    private final dev.patchproof.advisory.OsvClient osv;

    public RemediationPlanner(MavenRegistry registry, dev.patchproof.advisory.OsvClient osv) {
        this.registry = registry;
        this.osv = osv;
    }

    private record Pending(FindingInfo first, List<FindingInfo> fixable, ComparableVersion needed, List<String> candidates) {}

    /** A decided upgrade before it is applied to files. */
    public record Target(String packageName, String fromVersion, String toVersion, List<FindingInfo> findings,
                         List<Evidence> evidence) {}

    public record Decision(List<Target> targets, List<Blocker> blockers) {}

    public Decision decide(List<FindingInfo> findings) {
        Map<String, List<FindingInfo>> byPackage = new LinkedHashMap<>();
        for (FindingInfo f : findings) {
            byPackage.computeIfAbsent(f.packageName() + "@" + f.version(), k -> new ArrayList<>()).add(f);
        }
        List<Target> targets = new ArrayList<>();
        List<Blocker> blockers = new ArrayList<>();
        List<Pending> pending = new ArrayList<>();
        for (List<FindingInfo> group : byPackage.values()) {
            FindingInfo first = group.getFirst();
            List<FindingInfo> fixable = group.stream().filter(f -> !f.fixedVersions().isEmpty()).toList();
            List<FindingInfo> unfixable = group.stream().filter(f -> f.fixedVersions().isEmpty()).toList();
            if (!unfixable.isEmpty()) {
                blockers.add(new Blocker(first.packageName(), first.version(), ids(unfixable), aliases(unfixable),
                        "No fixed version is published for this release line in the advisory data.",
                        evidence(unfixable)));
            }
            if (fixable.isEmpty()) continue;

            ComparableVersion needed = fixable.stream()
                    .map(f -> f.fixedVersions().stream().map(ComparableVersion::new).min(Comparator.naturalOrder())
                            .orElseThrow())
                    .max(Comparator.naturalOrder()).orElseThrow();
            String[] ga = first.packageName().split(":", 2);
            List<String> published = registry.versions(ga[0], ga[1]);
            List<String> candidates = published.stream()
                    .filter(v -> !PRERELEASE.matcher(v).matches())
                    .filter(v -> new ComparableVersion(v).compareTo(needed) >= 0)
                    .sorted(Comparator.comparing(ComparableVersion::new))
                    .limit(CANDIDATES).toList();
            if (candidates.isEmpty()) {
                List<Evidence> evidence = new ArrayList<>(evidence(fixable));
                evidence.add(new Evidence("Registry metadata", registry.metadataUrl(ga[0], ga[1])));
                blockers.add(new Blocker(first.packageName(), first.version(), ids(fixable), aliases(fixable),
                        "The advisory names fixed version " + needed + " but no matching release is published on the "
                                + "registry.", evidence));
                continue;
            }
            pending.add(new Pending(first, fixable, needed, candidates));
        }

        // One batched OSV query screens every candidate: an upgrade must not walk into a newer advisory.
        List<dev.patchproof.advisory.PackageKey> keys = pending.stream().flatMap(p -> p.candidates().stream()
                .map(v -> new dev.patchproof.advisory.PackageKey("Maven", p.first().packageName(), v))).toList();
        var screened = keys.isEmpty() ? null : osv.queryAll(keys);

        for (Pending p : pending) {
            String name = p.first().packageName();
            String[] ga = name.split(":", 2);
            List<Evidence> evidence = new ArrayList<>(evidence(p.fixable()));
            String chosen = null;
            List<String> skipped = new ArrayList<>();
            boolean unknown = false;
            for (String v : p.candidates()) {
                var key = new dev.patchproof.advisory.PackageKey("Maven", name, v);
                if (screened == null || screened.failed().contains(key)) {
                    unknown = true;
                    chosen = v;
                    break;
                }
                List<String> own = screened.results().getOrDefault(key, List.of()).stream()
                        .map(dev.patchproof.advisory.OsvClient.VulnRef::id).sorted().toList();
                if (own.isEmpty()) {
                    chosen = v;
                    break;
                }
                skipped.add(v + " (" + String.join(", ", own) + ")");
            }
            if (chosen == null) {
                // Every screened release has advisories of its own: take the minimal fix, the verifier reports the rest.
                chosen = p.candidates().getFirst();
                evidence.add(new Evidence("No release from " + p.needed() + " up to " + p.candidates().getLast()
                        + " is free of known advisories; using the minimal fix", "https://osv.dev/list?ecosystem=Maven&q="
                        + name));
            } else if (!skipped.isEmpty()) {
                evidence.add(new Evidence("Skipped " + String.join("; ", skipped) + ": affected by newer advisories",
                        "https://osv.dev/list?ecosystem=Maven&q=" + name));
            }
            if (unknown) {
                evidence.add(new Evidence("OSV could not be asked about " + chosen + "; the verifier re-checks it",
                        "https://osv.dev/list?ecosystem=Maven&q=" + name));
            }
            evidence.add(new Evidence("Release " + chosen + " on Maven Central", MavenRegistry.artifactPage(ga[0], ga[1], chosen)));
            targets.add(new Target(name, p.first().version(), chosen, p.fixable(), evidence));
        }
        return new Decision(targets, blockers);
    }

    /** Applies the decided upgrades to the working copy's poms. */
    public Plan apply(Path workingCopy, Decision decision) {
        return apply(workingCopy, workingCopy, decision);
    }

    /** Same, for a Maven project in a subfolder; change paths stay relative to the repository root. */
    public Plan apply(Path workingCopy, Path project, Decision decision) {
        MavenPomEditor editor = MavenPomEditor.load(project);
        List<Change> changes = new ArrayList<>();
        List<Blocker> blockers = new ArrayList<>(decision.blockers());
        for (Target t : decision.targets()) {
            String[] ga = t.packageName().split(":", 2);
            List<List<String>> paths = t.findings().stream().flatMap(f -> f.paths().stream()).distinct().toList();
            Set<String> modules = new LinkedHashSet<>();
            paths.forEach(p -> modules.add(ga(p.getFirst())));
            List<String> via = paths.stream().map(p -> introducer(p, modules)).filter(v -> !v.isEmpty())
                    .distinct().toList();
            boolean direct = via.isEmpty();

            var edits = editor.setDeclaredVersion(ga[0], ga[1], t.fromVersion(), t.toVersion());
            if (!edits.isEmpty()) {
                var e = edits.getFirst();
                changes.add(new Change(t.packageName(), t.fromVersion(), t.toVersion(), e.strategy().name(),
                        workingCopy.relativize(e.pom()).toString(), describe(e), via, ids(t.findings()),
                        aliases(t.findings()), paths, t.evidence()));
                continue;
            }
            // Not declared here: pin it where the affected modules inherit their dependency management from.
            Set<Path> pinTargets = new LinkedHashSet<>();
            for (List<String> p : paths) pinTargets.add(editor.inheritanceRoot(artifactId(p.getFirst())));
            String comment = "PatchProof: pin " + (direct ? "" : "transitive ") + t.packageName() + " for "
                    + String.join(", ", ids(t.findings())) + (via.isEmpty() ? "" : " (via " + String.join(", ", via) + ")");
            for (Path pom : pinTargets) {
                var e = editor.pinManaged(pom, ga[0], ga[1], t.toVersion(), comment);
                changes.add(new Change(t.packageName(), t.fromVersion(), t.toVersion(), e.strategy().name(),
                        workingCopy.relativize(e.pom()).toString(), e.detail(), via, ids(t.findings()),
                        aliases(t.findings()), paths, t.evidence()));
            }
        }
        editor.save();
        return new Plan(changes, blockers);
    }

    public static List<Path> changedFiles(Path workingCopy, Plan plan) {
        return plan.changes().stream().map(c -> workingCopy.resolve(c.file())).distinct().toList();
    }

    private static String describe(MavenPomEditor.Edit e) {
        return switch (e.strategy()) {
            case VERSION_LITERAL -> "updated the version declared in " + e.detail();
            case VERSION_PROPERTY -> "updated " + e.detail();
            case PROPERTY_OVERRIDE -> e.detail();
            case MANAGED_PIN -> e.detail();
        };
    }

    /**
     * The direct dependency that brings the package in: the first node after the build's own modules. Empty when
     * the package itself is that direct dependency.
     */
    private static String introducer(List<String> path, Set<String> modules) {
        for (int i = 1; i < path.size() - 1; i++) {
            String node = ga(path.get(i));
            if (!modules.contains(node) && !node.startsWith(ga(path.getFirst()).split(":")[0] + ":")) return node;
        }
        return "";
    }

    private static String ga(String gav) {
        String[] parts = gav.split(":");
        return parts.length >= 2 ? parts[0] + ":" + parts[1] : gav;
    }

    private static String artifactId(String gav) {
        String[] parts = gav.split(":");
        return parts.length >= 2 ? parts[1] : gav;
    }

    private static List<String> ids(List<FindingInfo> findings) {
        return findings.stream().map(FindingInfo::advisoryId).distinct().toList();
    }

    private static List<String> aliases(List<FindingInfo> findings) {
        return findings.stream().flatMap(f -> f.aliases().stream()).distinct().toList();
    }

    private static List<Evidence> evidence(List<FindingInfo> findings) {
        List<Evidence> out = new ArrayList<>();
        for (FindingInfo f : findings) {
            out.add(new Evidence(f.advisoryId() + " on OSV", "https://osv.dev/vulnerability/" + f.advisoryId()));
            f.references().stream().limit(3).forEach(out::add);
        }
        return out.stream().distinct().toList();
    }
}
