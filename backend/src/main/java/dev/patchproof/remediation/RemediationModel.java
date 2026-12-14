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

    public record Plan(List<Change> changes, List<Blocker> blockers) {}

    public record Verification(boolean resolved, boolean targetedCleared, List<String> stillPresent,
                               List<String> remainingAdvisories, List<String> introducedFindings, boolean osvComplete,
                               String note) {
        public boolean passed() {
            return resolved && targetedCleared && introducedFindings.isEmpty() && osvComplete;
        }
    }

    public record Artifact(String path, String sha256, long bytes) {}

    public record Build(String status, String command, String runner, String failedStage, long durationMs,
                        List<String> errorExcerpt, List<Artifact> artifacts, String note) {
        public boolean passed() {
            return "PASSED".equals(status);
        }
    }
}
