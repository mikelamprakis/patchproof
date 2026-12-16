package dev.patchproof.integration;

import java.util.List;
import java.util.Map;

/** What an operator configures for an integration test, and what one run of it found. Stored as JSON. */
public final class IntegrationModel {

    private IntegrationModel() {}

    // --- configuration -------------------------------------------------------------------------------------------

    /**
     * @param services       the operator's own services, each built from a connected repository
     * @param dependencies   ready-made images they need, such as a database
     * @param suite          optional test command, run after the handshakes
     * @param allowInternet  off: the containers can only reach each other
     * @param startupSeconds how long each container may take to become ready
     */
    public record Config(List<Service> services, List<Dependency> dependencies, List<Handshake> handshakes, Suite suite,
                         Boolean allowInternet, Integer startupSeconds) {}

    /** name is also the host name the other containers use. artifact: path of the jar, or null to find it. */
    public record Service(String name, long repositoryId, int port, String healthPath, Map<String, String> env,
                          String artifact) {}

    public record Dependency(String name, String image, int port, Map<String, String> env) {}

    /** One request to one service, and what must come back. */
    public record Handshake(String name, String service, String method, String path, Map<String, String> headers,
                            String body, int expectedStatus, List<Expectation> expectations) {}

    /** op: EQUALS, CONTAINS or EXISTS. path: e.g. "items[0].price"; empty means the whole response text. */
    public record Expectation(String path, String op, String value) {}

    public record Suite(long repositoryId, String command) {}

    // --- result --------------------------------------------------------------------------------------------------

    /**
     * status: PASSED; FAILED (a check failed, or the upgraded service did not start); BLOCKED (the test could not
     * be carried out, e.g. Docker is missing or another service does not build); NOT_RUN (the build failed first).
     *
     * @param withoutUpgrade after a failure, the status of the same test without the upgrade
     */
    public record Result(long runId, Long setupId, String setupName, int setupVersion, boolean required, String status,
                         String failedStage, String note, List<TestedService> services, List<Check> checks,
                         SuiteResult suite, String withoutUpgrade, List<String> errorExcerpt, long durationMs) {

        public boolean passed() {
            return "PASSED".equals(status);
        }

        /** Keeps the pull request a draft. */
        public boolean blocksPullRequest() {
            return required && !passed();
        }

        /** The test ran into a problem of its own (as opposed to being skipped because the build failed). */
        public boolean problem() {
            return "FAILED".equals(status) || "BLOCKED".equals(status);
        }

        public List<String> failedChecks() {
            return checks.stream().filter(c -> "FAILED".equals(c.status())).map(Check::name).toList();
        }
    }

    /** role: CANDIDATE (the upgraded build), CURRENT (pinned default-branch commit) or DEPENDENCY (an image). */
    public record TestedService(String name, String role, String repository, String commit, String artifact,
                                String sha256, String image) {}

    /** status: PASSED, FAILED or NOT_RUN. */
    public record Check(String name, String service, String request, String status, int expectedStatus,
                        Integer actualStatus, List<String> failures, String response, long durationMs) {}

    public record SuiteResult(String repository, String command, String status, long durationMs) {}
}
