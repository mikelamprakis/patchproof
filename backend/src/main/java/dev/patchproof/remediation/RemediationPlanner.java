package dev.patchproof.remediation;

import dev.patchproof.advisory.VersionScheme;
import dev.patchproof.ecosystem.EcosystemAdapter;
import dev.patchproof.ecosystem.Ecosystems;
import dev.patchproof.remediation.RemediationModel.Blocker;
import dev.patchproof.remediation.RemediationModel.Change;
import dev.patchproof.remediation.RemediationModel.Evidence;
import dev.patchproof.remediation.RemediationModel.FindingInfo;
import dev.patchproof.remediation.RemediationModel.Plan;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

/**
 * Decides, per vulnerable package version, which published release to move to. Where and how the change is made is up
 * to the ecosystem ({@link EcosystemAdapter#apply}).
 *
 * <ul>
 *   <li>Target: the lowest published, non-prerelease version that fixes every advisory with a fix for this
 *       release line (the highest of the advisories' minimal fixes), checked against the registry, and not itself
 *       affected by any known advisory (OSV is asked about the candidates; a version with advisories of its own is
 *       skipped for the next one up). When OSV is unreachable the minimal fix is used and the verifier decides.</li>
 *   <li>Advisories without a fixed version become blockers; they never block fixes for other advisories.</li>
 * </ul>
 */
@Component
public class RemediationPlanner {

    /** How many published versions above the minimal fix are screened for advisories of their own. */
    static final int CANDIDATES = 12;

    private final Ecosystems ecosystems;
    private final dev.patchproof.advisory.OsvClient osv;

    public RemediationPlanner(Ecosystems ecosystems, dev.patchproof.advisory.OsvClient osv) {
        this.ecosystems = ecosystems;
        this.osv = osv;
    }

    private record Pending(FindingInfo first, List<FindingInfo> fixable, String needed, List<String> candidates) {}

    /** A decided upgrade before it is applied to files. */
    public record Target(String packageName, String fromVersion, String toVersion, List<FindingInfo> findings,
                         List<Evidence> evidence) {}

    public record Decision(List<Target> targets, List<Blocker> blockers) {}

    public Decision decide(List<FindingInfo> findings) {
        Map<String, List<FindingInfo>> byPackage = new LinkedHashMap<>();
        for (FindingInfo f : findings) {
            byPackage.computeIfAbsent(f.ecosystem() + ":" + f.packageName() + "@" + f.version(), k -> new ArrayList<>()).add(f);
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

            VersionScheme scheme = VersionScheme.of(first.ecosystem());
            EcosystemAdapter ecosystem = ecosystems.of(first.ecosystem());
            String needed = fixable.stream().map(f -> f.fixedVersions().stream().min(scheme).orElseThrow()).max(scheme).orElseThrow();
            List<String> published = ecosystem.publishedVersions(first.packageName());
            List<String> candidates = published.stream()
                    .filter(v -> !scheme.prerelease(v))
                    .filter(v -> scheme.compare(v, needed) >= 0)
                    .sorted(scheme)
                    .limit(CANDIDATES).toList();
            if (candidates.isEmpty()) {
                List<Evidence> evidence = new ArrayList<>(evidence(fixable));
                evidence.add(ecosystem.registryEvidence(first.packageName()));
                blockers.add(new Blocker(first.packageName(), first.version(), ids(fixable), aliases(fixable),
                        "The advisory names fixed version " + needed + " but no matching release is published on the "
                                + "registry.", evidence));
                continue;
            }
            pending.add(new Pending(first, fixable, needed, candidates));
        }

        // One batched OSV query screens every candidate: an upgrade must not walk into a newer advisory.
        List<dev.patchproof.advisory.PackageKey> keys = pending.stream().flatMap(p -> p.candidates().stream()
                .map(v -> new dev.patchproof.advisory.PackageKey(p.first().ecosystem(), p.first().packageName(), v))).toList();
        var screened = keys.isEmpty() ? null : osv.queryAll(keys);

        for (Pending p : pending) {
            String name = p.first().packageName();
            String onOsv = "https://osv.dev/list?ecosystem=" + p.first().ecosystem() + "&q="
                    + java.net.URLEncoder.encode(name, java.nio.charset.StandardCharsets.UTF_8);
            List<Evidence> evidence = new ArrayList<>(evidence(p.fixable()));
            String chosen = null;
            List<String> skipped = new ArrayList<>();
            boolean unknown = false;
            for (String v : p.candidates()) {
                var key = new dev.patchproof.advisory.PackageKey(p.first().ecosystem(), name, v);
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
                        + " is free of known advisories; using the minimal fix", onOsv));
            } else if (!skipped.isEmpty()) {
                evidence.add(new Evidence("Skipped " + String.join("; ", skipped) + ": affected by newer advisories",
                        onOsv));
            }
            if (unknown) {
                evidence.add(new Evidence("OSV could not be asked about " + chosen + "; the verifier re-checks it",
                        onOsv));
            }
            evidence.add(ecosystems.of(p.first().ecosystem()).releaseEvidence(name, chosen));
            targets.add(new Target(name, p.first().version(), chosen, p.fixable(), evidence));
        }
        return new Decision(targets, blockers);
    }

    public static List<Path> changedFiles(Path workingCopy, Plan plan) {
        return Stream.concat(plan.changes().stream().map(Change::file), plan.files() == null ? Stream.empty() : plan.files().stream())
                .map(workingCopy::resolve).distinct().toList();
    }

    public static List<String> ids(List<FindingInfo> findings) {
        return findings.stream().map(FindingInfo::advisoryId).distinct().toList();
    }

    public static List<String> aliases(List<FindingInfo> findings) {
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
