package dev.patchproof.ecosystem;

import dev.patchproof.exec.BuildRunner.Sandbox;
import dev.patchproof.inventory.ParsedModule;
import dev.patchproof.remediation.RemediationModel.Artifact;
import dev.patchproof.remediation.RemediationModel.Evidence;
import dev.patchproof.remediation.RemediationModel.Plan;
import dev.patchproof.remediation.RemediationPlanner.Decision;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Everything PatchProof needs to know about one package ecosystem. Detection, findings, pull requests, reports,
 * triggers and integration tests are the same for all of them.
 *
 * <p>A project folder comes from a repository and is untrusted: adapters only run its tools through the build
 * sandbox, and read and write its files through {@link ProjectFiles}.
 */
public interface EcosystemAdapter {

    /** note: why it failed, or something the operator should know. */
    record Inventory(boolean ok, String note, List<ParsedModule> modules) {
        public static Inventory failed(String note) {
            return new Inventory(false, note, List.of());
        }
    }

    /** One command of a build. stage: what people call it when it fails; null when the log has to tell. */
    record Step(String stage, List<String> command) {}

    /** note: what this build does not prove, for example because the project has no tests. */
    record BuildPlan(List<Step> steps, String note) {
        public String describe() {
            return steps.stream().map(s -> String.join(" ", s.command())).collect(Collectors.joining(" && "));
        }
    }

    record Analysis(String failedStage, String failedModule, List<String> excerpt) {}

    /** The ecosystem's name in OSV, which is also stored with snapshots and findings. */
    String ecosystem();

    /** What a supported project looks like, for messages: "Maven (pom.xml)". */
    String describe();

    /** Whether this folder is a project this adapter can handle completely. */
    boolean isProject(Path dir);

    /** Whether a project below another one of the same kind is separate from it, rather than a module of it. */
    default boolean standsAlone(Path dir) {
        return false;
    }

    /** For a folder that is almost a project: what is missing. Otherwise null. */
    default String missing(Path dir) {
        return null;
    }

    Inventory inventory(Path project, Path log) throws IOException;

    /** Versions that can be installed today; empty when the registry does not know the package. */
    List<String> publishedVersions(String packageName);

    Evidence registryEvidence(String packageName);

    Evidence releaseEvidence(String packageName, String version);

    /**
     * Applies the decided upgrades to the project's files. An upgrade that cannot be applied becomes a blocker and
     * never holds back the others. Changed files are relative to the working copy.
     */
    Plan apply(Path workingCopy, Path project, Decision decision, Path log, Runnable heartbeat) throws IOException;

    /** command: the operator's own build command, or null for the ecosystem's default. */
    BuildPlan build(Path project, String command) throws IOException;

    Sandbox sandbox();

    Analysis analyze(String stage, List<String> log);

    List<Artifact> artifacts(Path workingCopy, Path project) throws IOException;
}
