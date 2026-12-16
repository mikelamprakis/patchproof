package dev.patchproof.integration;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.integration.IntegrationModel.Check;
import dev.patchproof.integration.IntegrationModel.Ci;
import dev.patchproof.integration.IntegrationModel.CiRun;
import dev.patchproof.integration.IntegrationModel.Handshake;
import dev.patchproof.integration.IntegrationModel.Result;
import dev.patchproof.integration.IntegrationModel.Service;
import dev.patchproof.integration.IntegrationModel.TestedService;
import dev.patchproof.integration.IntegrationTester.Candidate;
import dev.patchproof.integration.IntegrationTester.Request;
import dev.patchproof.scm.GitHubActions;
import dev.patchproof.scm.GitHubActions.ActionsException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Carries out an integration test in the operator's own CI. PatchProof starts their workflow with the exact commits
 * and the handshakes, waits for that run, and reads the answers the workflow hands back. The workflow only reports
 * what came back: whether it is right is decided here, by the same rules as in the container option.
 */
@Component
public class CiTester {

    static final String ARTIFACT = "patchproof-results";
    static final String RESULTS = "patchproof-results.json";
    private static final int MAX_POLL_ERRORS = 10;
    private static final Logger log = LoggerFactory.getLogger(CiTester.class);

    private final GitHubActions actions;
    private final CurrentVersions current;
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final Duration pollInterval;

    public CiTester(GitHubActions actions, CurrentVersions current, JdbcClient jdbc, ObjectMapper json, PatchProofProperties props) {
        this.actions = actions;
        this.current = current;
        this.jdbc = jdbc;
        this.json = json;
        this.pollInterval = props.integration().ciPollInterval();
    }

    Result once(Request r, Candidate candidate, long started) {
        Ci ci = r.config().ci();
        List<TestedService> tested = new ArrayList<>();
        CiRun run = null;
        try {
            for (Service s : r.config().services()) tested.add(planned(s, candidate));
            String repo = current.repository(ci.repositoryId()).fullName();
            run = new CiRun(repo, ci.workflow(), null, null, null, List.of());

            List<Map<String, Object>> services = new ArrayList<>();
            for (TestedService s : tested) {
                services.add(Map.of("name", s.name(), "repository", s.repository(), "commit", s.commit(), "upgraded", "CANDIDATE".equals(s.role())));
            }
            Map<String, String> inputs = new LinkedHashMap<>();
            inputs.put("patchproof_run", "PatchProof test " + r.runId() + (candidate == null ? "" : ": upgrade of " + candidate.repository()));
            inputs.put("services", json.writeValueAsString(services));
            inputs.put("handshakes", json.writeValueAsString(requests(r.config().handshakes())));
            IntegrationTester.note(r.log(), "Starting the workflow " + ci.workflow() + " in " + repo + " with " + inputs.get("services"));
            String ref = ci.ref() != null ? ci.ref() : jdbc.sql("SELECT default_branch FROM repository WHERE id = :id")
                    .param("id", ci.repositoryId()).query(String.class).single();
            GitHubActions.Run started2 = actions.dispatch(repo, ci.workflow(), ref, inputs);
            run = new CiRun(repo, ci.workflow(), started2.id(), started2.url(), null, List.of());
            jdbc.sql("UPDATE integration_run SET ci_repository = :repo, ci_run_id = :run, ci_url = :url WHERE id = :id")
                    .param("repo", repo).param("run", started2.id()).param("url", started2.url()).param("id", r.runId()).update();
            IntegrationTester.note(r.log(), "Workflow run: " + started2.url());

            String conclusion = await(r, repo, started2.id(), Duration.ofMinutes(ci.timeoutMinutes()));
            if (conclusion == null) {
                return result(r, "BLOCKED", "workflow", "The workflow did not finish within " + ci.timeoutMinutes() + " minutes and was cancelled.",
                        tested, List.of(), run, started);
            }
            List<String> steps = "success".equals(conclusion) ? List.of() : failedSteps(repo, started2.id());
            run = new CiRun(repo, ci.workflow(), started2.id(), started2.url(), conclusion, steps);
            return judge(r, run, tested, actions.artifactFile(repo, started2.id(), ARTIFACT, RESULTS), started);
        } catch (RuntimeException e) {
            if (!(e instanceof ActionsException)) log.warn("Integration test {} stopped: {}", r.runId(), e.toString());
            if (run != null && run.runId() != null && run.conclusion() == null) cancel(run.repository(), run.runId());
            return result(r, "BLOCKED", "workflow", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), tested, List.of(), run, started);
        }
    }

    /** Cancels a workflow a crashed or restarted test left running. */
    void cancelLeftover(long integrationRunId) {
        jdbc.sql("SELECT ci_repository, ci_run_id FROM integration_run WHERE id = :id AND ci_run_id IS NOT NULL AND completed_at IS NULL")
                .param("id", integrationRunId).query((rs, n) -> new CiRun(rs.getString(1), null, rs.getLong(2), null, null, null))
                .optional().ifPresent(x -> cancel(x.repository(), x.runId()));
    }

    // --- steps ---------------------------------------------------------------------------------------------------

    private TestedService planned(Service s, Candidate candidate) {
        if (candidate != null && candidate.repositoryId() == s.repositoryId()) {
            return new TestedService(s.name(), "CANDIDATE", candidate.repository(), candidate.commit(), null, null, null);
        }
        var repo = current.repository(s.repositoryId());
        if (repo.commit() == null) {
            throw new IllegalStateException("There is no dependency inventory of " + repo.fullName() + " yet, so its current commit is unknown.");
        }
        return new TestedService(s.name(), "CURRENT", repo.fullName(), repo.commit(), null, null, null);
    }

    /** What the workflow needs to send each request. What is expected stays here. */
    static List<Map<String, Object>> requests(List<Handshake> handshakes) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Handshake h : handshakes) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", h.name());
            m.put("service", h.service());
            m.put("method", h.method());
            m.put("path", h.path());
            m.put("headers", h.headers());
            m.put("body", h.body());
            out.add(m);
        }
        return out;
    }

    /** The conclusion, or null when the time is up. Short GitHub outages are waited out. */
    private String await(Request r, String repo, long runId, Duration timeout) {
        Instant deadline = Instant.now().plus(timeout);
        int errors = 0;
        while (true) {
            try {
                var state = actions.state(repo, runId);
                errors = 0;
                if (state.completed()) return state.conclusion() == null ? "unknown" : state.conclusion();
            } catch (ActionsException e) {
                boolean temporary = e.status() == 0 || e.status() == 429 || e.status() >= 500;
                if (!temporary || ++errors >= MAX_POLL_ERRORS) throw e;
            }
            if (Instant.now().isAfter(deadline)) {
                cancel(repo, runId);
                return null;
            }
            r.heartbeat().run();
            try {
                Thread.sleep(pollInterval);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for the workflow.");
            }
        }
    }

    private Result judge(Request r, CiRun run, List<TestedService> planned, byte[] file, long started) {
        JsonNode results = null;
        if (file != null) {
            try {
                results = json.readTree(file);
            } catch (RuntimeException e) {
                return result(r, "BLOCKED", "results", "The workflow handed back a " + RESULTS + " that is not valid JSON.", planned, List.of(), run, started);
            }
        }
        // The versions the workflow says it tested. Anything but the requested commit proves nothing about this upgrade.
        List<TestedService> tested = new ArrayList<>();
        boolean reported = true;
        for (TestedService s : planned) {
            JsonNode seen = results == null ? null : results.path("services").path(s.name());
            String commit = text(seen, "commit");
            if (commit == null) reported = false;
            else if (!commit.equals(s.commit())) {
                return result(r, "BLOCKED", "results", "The workflow tested commit " + shorten(commit) + " of " + s.name() + " instead of "
                        + shorten(s.commit()) + ".", planned, List.of(), run, started);
            }
            String sha = text(seen, "sha256");
            tested.add(new TestedService(s.name(), s.role(), s.repository(), s.commit(), text(seen, "artifact"),
                    sha != null && sha.matches("[0-9a-f]{64}") ? sha : null, null));
        }

        Map<String, JsonNode> answers = new HashMap<>();
        if (results != null) results.path("handshakes").forEach(a -> answers.put(a.path("name").asString(""), a));
        List<Check> checks = new ArrayList<>();
        for (Handshake h : r.config().handshakes()) {
            JsonNode a = answers.get(h.name());
            if (a == null) continue;
            checks.add(IntegrationTester.judge(h, a.path("status").isInt() ? a.get("status").asInt() : null,
                    a.path("body").asString(""), a.path("error").asString("no answer recorded"), a.path("durationMs").asLong(0)));
        }
        for (Check c : checks) {
            IntegrationTester.note(r.log(), c.status() + "  " + c.name() + " (" + c.request() + ")"
                    + (c.failures().isEmpty() ? "" : ": " + String.join("; ", c.failures())));
        }
        long failed = checks.stream().filter(c -> "FAILED".equals(c.status())).count();
        int total = r.config().handshakes().size();
        String status = "PASSED";
        String stage = null;
        String note = reported ? null : "The workflow did not report which commits it tested.";
        if (failed > 0) {
            status = "FAILED";
            stage = "handshake";
            note = total == 1 ? "The handshake failed." : failed + " of " + total + " handshakes failed.";
        } else if (!"success".equals(run.conclusion())) {
            boolean failure = "failure".equals(run.conclusion()) || "timed_out".equals(run.conclusion());
            status = failure ? "FAILED" : "BLOCKED";
            stage = "workflow";
            note = failure ? "The workflow " + ("timed_out".equals(run.conclusion()) ? "ran out of time" : "failed")
                    + (run.failedSteps().isEmpty() ? "." : " at: " + String.join(", ", run.failedSteps()) + ".")
                    : "The workflow ended as \"" + run.conclusion().replace('_', ' ') + "\".";
        } else if (checks.size() < total) {
            status = "BLOCKED";
            stage = "results";
            note = checks.isEmpty() ? "The workflow finished, but did not hand back the answers to the handshakes (artifact " + ARTIFACT + ")."
                    : "The workflow handed back only " + checks.size() + " of " + total + " handshakes.";
        }
        return result(r, status, stage, note, tested, checks, run, started);
    }

    private static Result result(Request r, String status, String stage, String note, List<TestedService> tested, List<Check> checks,
                                 CiRun run, long started) {
        if (note != null) IntegrationTester.note(r.log(), status + ": " + note);
        List<Check> all = new ArrayList<>();
        for (Handshake h : r.config().handshakes()) {
            all.add(checks.stream().filter(c -> c.name().equals(h.name())).findFirst().orElseGet(() -> IntegrationTester.notRun(h)));
        }
        return new Result(r.runId(), r.setupId(), r.setupName(), r.setupVersion(), r.required(), status, stage, note, tested, all,
                null, null, List.of(), (System.nanoTime() - started) / 1_000_000, run);
    }

    private List<String> failedSteps(String repo, long runId) {
        try {
            return actions.failedSteps(repo, runId);
        } catch (RuntimeException e) {
            return List.of();   // only explains the failure
        }
    }

    private void cancel(String repo, long runId) {
        try {
            actions.cancel(repo, runId);
        } catch (RuntimeException e) {
            log.warn("Could not cancel workflow run {} in {}: {}", runId, repo, e.getMessage());
        }
    }

    private static String text(JsonNode n, String field) {
        return n == null ? null : n.path(field).asString(null);
    }

    private static String shorten(String commit) {
        return commit.length() > 12 ? commit.substring(0, 12) : commit;
    }
}
