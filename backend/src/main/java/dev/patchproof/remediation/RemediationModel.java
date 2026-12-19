package dev.patchproof.remediation;

import java.util.List;

/** Plain records stored as JSON on remediation_attempt and rendered into PRs and reports. */
public final class RemediationModel {

    private RemediationModel() {}

    public record Evidence(String label, String url) {}

    /** One open finding as input to planning. */
    public record FindingInfo(long id, String advisoryId, List<String> aliases, String severity, String summary,
                              String ecosystem, String packageName, String version, List<String> fixedVersions,
                              List<List<String>> paths, List<String> scopes, List<Evidence> references) {}

    public record Change(String packageName, String fromVersion, String toVersion, String strategy, String file,
                         String detail, List<String> introducedVia, List<String> advisories, List<String> aliases,
                         List<List<String>> paths, List<Evidence> evidence) {}

    public record Blocker(String packageName, String version, List<String> advisories, List<String> aliases,
                          String reason, List<Evidence> evidence) {}

    /** files: every changed file, when there are more than the changes name (lockfiles). Null in older records. */
    public record Plan(List<Change> changes, List<Blocker> blockers, List<String> files) {
        public Plan(List<Change> changes, List<Blocker> blockers) {
            this(changes, blockers, List.of());
        }
    }

    public record Verification(boolean resolved, boolean targetedCleared, List<String> stillPresent,
                               List<String> remainingAdvisories, List<String> introducedFindings, boolean osvComplete,
                               String note) {
        public boolean passed() {
            return resolved && targetedCleared && introducedFindings.isEmpty() && osvComplete;
        }
    }

    public record Artifact(String path, String sha256, long bytes) {}

    /** projects: each project's own build, in a repository that has several. Null or empty otherwise. */
    public record Build(String status, String command, String runner, String failedStage, long durationMs,
                        List<String> errorExcerpt, List<Artifact> artifacts, String note, List<ProjectBuild> projects) {
        public Build(String status, String command, String runner, String failedStage, long durationMs,
                     List<String> errorExcerpt, List<Artifact> artifacts, String note) {
            this(status, command, runner, failedStage, durationMs, errorExcerpt, artifacts, note, List.of());
        }

        public List<ProjectBuild> perProject() {
            return projects == null ? List.of() : projects;
        }

        public boolean passed() {
            return "PASSED".equals(status);
        }
    }

    /** dir: the project's folder, "" for the root. changed: false when it was only built for the integration tests. */
    public record ProjectBuild(String dir, String ecosystem, boolean changed, Build build) {}

    /** One tool call of the repair loop: APPLIED, REFUSED (policy or limits) or FAILED (e.g. text not found). */
    public record RepairEdit(String tool, String file, String status, String reason, int linesChanged) {}

    /** One repair attempt: the model's edits, then the original build rerun by PatchProof. */
    public record RepairAttempt(int number, long durationMs, String summary, String stopReason, List<RepairEdit> edits,
                                String buildStatus, String failedStage, List<String> errorExcerpt,
                                List<RepairStep> conversation) {}

    /**
     * One step of a repair attempt's conversation, for the dashboard only (never in PRs, reports or email).
     * kind: model (what the model wrote) or tool (a call PatchProof carried out or refused, and its result).
     */
    public record RepairStep(String kind, String text, String tool, String path, boolean error, String oldText,
                             String newText) {
        public static RepairStep model(String text) {
            return new RepairStep("model", text, null, null, false, null, null);
        }

        public static RepairStep tool(String tool, String path, boolean error, String result, String oldText, String newText) {
            return new RepairStep("tool", result, tool, path, error, oldText, newText);
        }
    }

    /**
     * The bounded AI repair of a build the upgrade broke. status: REPAIRED (build passes, repair committed),
     * FAILED (still failing; edits discarded), NO_EDITS (the model proposed nothing usable), ERROR (the model could
     * not be reached). needsReview lists changed files a person must review before the PR is ready.
     */
    public record Repair(String status, String provider, String note, String originalStage, List<String> originalErrors,
                         List<RepairAttempt> attempts, String diff, String commit, List<String> changedFiles,
                         List<String> needsReview) {
        public boolean repaired() {
            return "REPAIRED".equals(status);
        }
    }
}
