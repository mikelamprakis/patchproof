package dev.patchproof.ecosystem;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.exec.BuildRunner;
import dev.patchproof.exec.BuildRunner.Sandbox;
import dev.patchproof.inventory.MavenTreeParser;
import dev.patchproof.inventory.MavenTreeResolver;
import dev.patchproof.remediation.BuiltArtifacts;
import dev.patchproof.remediation.MavenLogAnalyzer;
import dev.patchproof.remediation.MavenPomEditor;
import dev.patchproof.remediation.MavenRegistry;
import dev.patchproof.remediation.RemediationModel.Artifact;
import dev.patchproof.remediation.RemediationModel.Blocker;
import dev.patchproof.remediation.RemediationModel.Change;
import dev.patchproof.remediation.RemediationModel.Evidence;
import dev.patchproof.remediation.RemediationModel.Plan;
import dev.patchproof.remediation.RemediationPlanner;
import dev.patchproof.remediation.RemediationPlanner.Decision;
import dev.patchproof.remediation.RemediationPlanner.Target;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Maven. An upgrade edits the declaration in the repository (literal, property, managed); otherwise it pins the
 * version in the dependencyManagement of the pom the affected modules inherit from, naming the direct dependency
 * that brings the package in.
 */
@Component
public class MavenAdapter implements EcosystemAdapter {

    private final MavenTreeResolver resolver;
    private final MavenTreeParser parser;
    private final MavenRegistry registry;
    private final PatchProofProperties props;

    public MavenAdapter(MavenTreeResolver resolver, MavenTreeParser parser, MavenRegistry registry, PatchProofProperties props) {
        this.resolver = resolver;
        this.parser = parser;
        this.registry = registry;
        this.props = props;
    }

    @Override
    public String ecosystem() {
        return MavenTreeParser.ECOSYSTEM;
    }

    @Override
    public String describe() {
        return "Maven (pom.xml)";
    }

    @Override
    public boolean isProject(Path dir) {
        return Files.isRegularFile(dir.resolve("pom.xml"));
    }

    @Override
    public Inventory inventory(Path project, Path log) throws IOException {
        var resolved = resolver.resolve(project, log);
        if (!resolved.ok()) {
            return Inventory.failed(resolved.timedOut() ? "Dependency resolution timed out." : "Maven could not resolve the dependency tree.");
        }
        return new Inventory(true, null, parser.parse(resolved.modules()));
    }

    @Override
    public List<String> publishedVersions(String packageName) {
        String[] ga = packageName.split(":", 2);
        return registry.versions(ga[0], ga[1]);
    }

    @Override
    public Evidence registryEvidence(String packageName) {
        String[] ga = packageName.split(":", 2);
        return new Evidence("Registry metadata", registry.metadataUrl(ga[0], ga[1]));
    }

    @Override
    public Evidence releaseEvidence(String packageName, String version) {
        String[] ga = packageName.split(":", 2);
        return new Evidence("Release " + version + " on Maven Central", MavenRegistry.artifactPage(ga[0], ga[1], version));
    }

    @Override
    public Plan apply(Path workingCopy, Path project, Decision decision, Path log, Runnable heartbeat) {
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
                changes.add(change(t, t.toVersion(), e.strategy().name(), workingCopy.relativize(e.pom()).toString(), describe(e), via, paths));
                continue;
            }
            // Not declared here: pin it where the affected modules inherit their dependency management from.
            Set<Path> pinTargets = new LinkedHashSet<>();
            for (List<String> p : paths) pinTargets.add(editor.inheritanceRoot(artifactId(p.getFirst())));
            List<String> ids = RemediationPlanner.ids(t.findings());
            String comment = "PatchProof: pin " + (direct ? "" : "transitive ") + t.packageName() + " for "
                    + String.join(", ", ids) + (via.isEmpty() ? "" : " (via " + String.join(", ", via) + ")");
            for (Path pom : pinTargets) {
                var e = editor.pinManaged(pom, ga[0], ga[1], t.toVersion(), comment);
                changes.add(change(t, t.toVersion(), e.strategy().name(), workingCopy.relativize(e.pom()).toString(), e.detail(), via, paths));
            }
        }
        editor.save();
        return new Plan(changes, blockers, List.of());
    }

    static Change change(Target t, String toVersion, String strategy, String file, String detail, List<String> via, List<List<String>> paths) {
        return new Change(t.packageName(), t.fromVersion(), toVersion, strategy, file, detail, via,
                RemediationPlanner.ids(t.findings()), RemediationPlanner.aliases(t.findings()), paths, t.evidence());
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

    @Override
    public BuildPlan build(Path project, String command) {
        return new BuildPlan(List.of(new Step(null, BuildRunner.parse(command != null ? command : props.remediation().defaultBuildCommand()))), null);
    }

    @Override
    public Sandbox sandbox() {
        var r = props.runner();
        return new Sandbox(r.image(), r.cacheVolume(), "/root/.m2", Map.of(), Map.of());
    }

    @Override
    public Analysis analyze(String stage, List<String> log) {
        var a = MavenLogAnalyzer.analyze(log);
        return new Analysis(a.failedStage() == null ? "build" : a.failedStage(), a.failedModule(), a.excerpt());
    }

    @Override
    public List<Artifact> artifacts(Path workingCopy, Path project) throws IOException {
        return BuiltArtifacts.list(workingCopy, project);
    }
}
