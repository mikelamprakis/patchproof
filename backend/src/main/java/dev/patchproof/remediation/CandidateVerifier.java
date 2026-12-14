package dev.patchproof.remediation;

import dev.patchproof.advisory.AdvisoryStore.StoredAdvisory;
import dev.patchproof.advisory.AdvisorySync;
import dev.patchproof.advisory.OsvClient;
import dev.patchproof.advisory.PackageKey;
import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.inventory.MavenTreeParser;
import dev.patchproof.inventory.MavenTreeResolver;
import dev.patchproof.remediation.RemediationModel.Change;
import dev.patchproof.remediation.RemediationModel.FindingInfo;
import dev.patchproof.remediation.RemediationModel.Plan;
import dev.patchproof.remediation.RemediationModel.Verification;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Resolves the patched project again and checks it against OSV: the targeted versions must be gone, the targeted
 * advisories must no longer match, and the upgrade must not bring in advisories the repository did not have.
 */
@Component
public class CandidateVerifier {

    private final MavenTreeResolver resolver;
    private final MavenTreeParser parser;
    private final OsvClient osv;
    private final AdvisorySync advisories;
    private final ObjectMapper json;
    private final PatchProofProperties.Remediation props;

    public CandidateVerifier(MavenTreeResolver resolver, MavenTreeParser parser, OsvClient osv, AdvisorySync advisories,
                             ObjectMapper json, PatchProofProperties properties) {
        this.resolver = resolver;
        this.parser = parser;
        this.osv = osv;
        this.advisories = advisories;
        this.json = json;
        this.props = properties.remediation();
    }

    public Verification verify(Path workingCopy, Path log, Plan plan, List<FindingInfo> baseFindings) throws IOException {
        var resolved = resolver.resolve(workingCopy, log);
        if (!resolved.ok()) {
            return new Verification(false, false, List.of(), List.of(), List.of(), false,
                    resolved.timedOut() ? "Dependency resolution timed out." : "Dependency resolution failed; see the log.");
        }
        List<JsonNode> trees = resolved.modules();
        Set<PackageKey> packages = new LinkedHashSet<>();
        for (var module : parser.parse(trees)) {
            module.packages().forEach(p -> packages.add(new PackageKey(MavenTreeParser.ECOSYSTEM, p.name(), p.version())));
        }

        List<String> stillPresent = new ArrayList<>();
        for (Change c : plan.changes()) {
            if (packages.contains(new PackageKey(MavenTreeParser.ECOSYSTEM, c.packageName(), c.fromVersion()))) {
                stillPresent.add(c.packageName() + ":" + c.fromVersion());
            }
        }

        var outcome = osv.queryAll(List.copyOf(packages));
        Map<String, StoredAdvisory> stored = advisories.sync(outcome.results());
        boolean complete = outcome.failed().isEmpty();

        Map<String, Set<String>> targeted = new HashMap<>();
        for (Change c : plan.changes()) targeted.computeIfAbsent(c.packageName(), k -> new HashSet<>()).addAll(c.advisories());
        Map<String, Set<String>> known = new HashMap<>();
        for (FindingInfo f : baseFindings) known.computeIfAbsent(f.packageName(), k -> new HashSet<>()).add(f.advisoryId());

        Set<String> remaining = new LinkedHashSet<>();
        Set<String> introduced = new LinkedHashSet<>();
        for (var e : outcome.results().entrySet()) {
            PackageKey key = e.getKey();
            for (var ref : e.getValue()) {
                StoredAdvisory adv = stored.get(ref.id());
                if (adv == null) {
                    complete = false;
                    continue;
                }
                if (adv.withdrawn() != null) continue;
                String label = adv.canonicalId() + " in " + key.name() + ":" + key.version();
                if (targeted.getOrDefault(key.name(), Set.of()).contains(adv.canonicalId())) {
                    remaining.add(label);
                } else if (!known.getOrDefault(key.name(), Set.of()).contains(adv.canonicalId())) {
                    introduced.add(label);
                }
            }
        }
        String note = complete ? null : "OSV could not be fully queried for the candidate; new findings may be missing.";
        return new Verification(true, stillPresent.isEmpty() && remaining.isEmpty(), stillPresent,
                List.copyOf(remaining), List.copyOf(introduced), complete, note);
    }
}
