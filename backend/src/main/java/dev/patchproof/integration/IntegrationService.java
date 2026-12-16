package dev.patchproof.integration;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.integration.IntegrationModel.Check;
import dev.patchproof.integration.IntegrationModel.Config;
import dev.patchproof.integration.IntegrationModel.Result;
import dev.patchproof.jobs.JobQueue;
import dev.patchproof.web.Rows;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/** Integration test setups and their runs. */
@Service
public class IntegrationService {

    public static final String JOB_TYPE = "INTEGRATION_TEST";

    public record Settings(String name, Boolean enabled, Boolean required, Config config) {}

    private record Setup(long id, String name, boolean required, int version, Config config) {}

    private static final String SETUPS = """
            SELECT s.id, s.name, s.enabled, s.environment, s.required, s.version, s.config::text AS config_json, s.updated_at,
                   (SELECT to_json(x) FROM (SELECT r.id, r.attempt_id AS "attemptId", a.scan_run_id AS "scanRunId", r.status,
                           r.created_at AS "createdAt", r.completed_at AS "completedAt"
                    FROM integration_run r LEFT JOIN remediation_attempt a ON a.id = r.attempt_id
                    WHERE r.setup_id = s.id ORDER BY r.id DESC LIMIT 1) x)::text AS last_run_json
            FROM integration_setup s""";

    private static final String RUNS = """
            SELECT r.id, r.setup_id, r.attempt_id, a.scan_run_id, p.full_name AS upgraded_repository, r.status,
                   r.result::text AS result_json, r.requested_by, r.created_at, r.started_at, r.completed_at
            FROM integration_run r
            LEFT JOIN remediation_attempt a ON a.id = r.attempt_id
            LEFT JOIN repository p ON p.id = a.repository_id""";

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final JobQueue jobs;
    private final IntegrationTester tester;
    private final Path workDir;

    public IntegrationService(JdbcClient jdbc, ObjectMapper json, JobQueue jobs, IntegrationTester tester, PatchProofProperties props) {
        this.jdbc = jdbc;
        this.json = json;
        this.jobs = jobs;
        this.tester = tester;
        this.workDir = Path.of(props.workDir()).toAbsolutePath().normalize();
    }

    // --- setups --------------------------------------------------------------------------------------------------

    public List<Map<String, Object>> setups() {
        return jdbc.sql(SETUPS + " ORDER BY s.name, s.id").query(Rows.mapper(json)).list();
    }

    public Map<String, Object> setup(long id) {
        return jdbc.sql(SETUPS + " WHERE s.id = :id").param("id", id).query(Rows.mapper(json)).optional().orElseThrow(IntegrationService::notFound);
    }

    @Transactional
    public Map<String, Object> create(Settings s, String operator) {
        Config config = checked(s);
        long id = jdbc.sql("""
                        INSERT INTO integration_setup (name, enabled, required, config, created_by)
                        VALUES (:name, :enabled, :required, :config::jsonb, :by) RETURNING id""")
                .param("name", s.name().strip()).param("enabled", !Boolean.FALSE.equals(s.enabled()))
                .param("required", !Boolean.FALSE.equals(s.required())).param("config", json.writeValueAsString(config))
                .param("by", operator).query(Long.class).single();
        return setup(id);
    }

    @Transactional
    public Map<String, Object> update(long id, Settings s) {
        Config config = checked(s);
        int n = jdbc.sql("""
                        UPDATE integration_setup SET name = :name, enabled = COALESCE(:enabled, enabled),
                               required = COALESCE(:required, required), config = :config::jsonb,
                               version = version + 1, updated_at = now() WHERE id = :id""")
                .param("name", s.name().strip()).param("enabled", s.enabled()).param("required", s.required())
                .param("config", json.writeValueAsString(config)).param("id", id).update();
        if (n == 0) throw notFound();
        return setup(id);
    }

    public Map<String, Object> setEnabled(long id, boolean enabled) {
        if (jdbc.sql("UPDATE integration_setup SET enabled = :e, updated_at = now() WHERE id = :id")
                .param("e", enabled).param("id", id).update() == 0) throw notFound();
        return setup(id);
    }

    public void delete(long id) {
        if (jdbc.sql("DELETE FROM integration_setup WHERE id = :id").param("id", id).update() == 0) throw notFound();
    }

    private Config checked(Settings s) {
        if (s.name() == null || s.name().isBlank() || s.name().strip().length() > 80) {
            throw new IllegalArgumentException("Give the setup a name of at most 80 characters.");
        }
        Config config = SetupValidator.normalise(s.config());
        Set<Long> ids = new LinkedHashSet<>(config.services().stream().map(IntegrationModel.Service::repositoryId).toList());
        if (config.suite() != null) ids.add(config.suite().repositoryId());
        int known = jdbc.sql("SELECT count(*) FROM repository WHERE id IN (:ids) AND removed_at IS NULL").param("ids", ids)
                .query(Integer.class).single();
        if (known != ids.size()) throw new IllegalArgumentException("Pick a connected repository for every service.");
        return config;
    }

    private java.util.Optional<Setup> load(long id) {
        return jdbc.sql("SELECT id, name, required, version, config::text FROM integration_setup WHERE id = :id").param("id", id)
                .query((rs, n) -> new Setup(rs.getLong(1), rs.getString(2), rs.getBoolean(3), rs.getInt(4),
                        json.readValue(rs.getString(5), Config.class))).optional();
    }

    // --- runs ----------------------------------------------------------------------------------------------------

    public List<Map<String, Object>> runs(long setupId) {
        return jdbc.sql(RUNS + " WHERE r.setup_id = :id ORDER BY r.id DESC LIMIT 10").param("id", setupId).query(Rows.mapper(json)).list();
    }

    /** The log file of a run, or null. */
    public String logPath(long runId) {
        return jdbc.sql("SELECT COALESCE(log_path, '') FROM integration_run WHERE id = :id").param("id", runId)
                .query(String.class).optional().orElseThrow(IntegrationService::notFound);
    }

    /** "Test now": the current versions of every service, without an upgrade. */
    @Transactional
    public long testNow(long setupId, String operator) {
        jdbc.sql("SELECT id FROM integration_setup WHERE id = :id FOR UPDATE").param("id", setupId).query(Long.class).optional()
                .orElseThrow(IntegrationService::notFound);
        boolean active = jdbc.sql("""
                        SELECT count(*) FROM integration_run WHERE setup_id = :id AND attempt_id IS NULL AND status IN ('QUEUED', 'RUNNING')""")
                .param("id", setupId).query(Integer.class).single() > 0;
        if (active) throw new ResponseStatusException(HttpStatus.CONFLICT, "This setup is already being tested.");
        long run = jdbc.sql("INSERT INTO integration_run (setup_id, status, requested_by) VALUES (:s, 'QUEUED', :by) RETURNING id")
                .param("s", setupId).param("by", operator).query(Long.class).single();
        jobs.enqueue(JOB_TYPE, "{\"integrationRunId\":" + run + "}", "integration:" + run, 2);
        return run;
    }

    void execute(long runId, Runnable heartbeat) {
        Long setupId = jdbc.sql("SELECT setup_id FROM integration_run WHERE id = :id AND status IN ('QUEUED', 'RUNNING')")
                .param("id", runId).query((rs, n) -> (Long) rs.getObject(1)).list().stream().findFirst().orElse(null);
        Setup setup = setupId == null ? null : load(setupId).orElse(null);
        if (setup == null) {
            stop(runId, "The setup was deleted before the test started.");
            return;
        }
        Path log = workDir.resolve("integration").resolve("logs").resolve(runId + ".log");
        jdbc.sql("UPDATE integration_run SET status = 'RUNNING', started_at = now(), log_path = :log WHERE id = :id")
                .param("log", log.toString()).param("id", runId).update();
        finish(tester.run(new IntegrationTester.Request(runId, setup.id(), setup.name(), setup.version(), setup.required(),
                setup.config(), null, log, heartbeat)));
    }

    void stop(long runId, String reason) {
        jdbc.sql("""
                        UPDATE integration_run SET status = 'BLOCKED', completed_at = now(), result = :r::jsonb
                        WHERE id = :id AND status IN ('QUEUED', 'RUNNING')""")
                .param("r", json.writeValueAsString(new Result(runId, null, null, 0, false, "BLOCKED", "environment", reason,
                        List.of(), List.of(), null, null, List.of(), 0))).param("id", runId).update();
    }

    /**
     * Tests an upgraded repository in every enabled setup it belongs to. Never throws for a failed test: the result
     * says what happened. candidate is null when the upgrade does not build; the setups are then listed as not run.
     */
    public List<Result> verify(long attemptId, long repositoryId, IntegrationTester.Candidate candidate, Path log, Runnable heartbeat) {
        jdbc.sql("DELETE FROM integration_run WHERE attempt_id = :a").param("a", attemptId).update();   // an earlier try
        List<Long> ids = jdbc.sql("SELECT id FROM integration_setup WHERE enabled AND config @> :match::jsonb ORDER BY name, id")
                .param("match", "{\"services\":[{\"repositoryId\":" + repositoryId + "}]}").query(Long.class).list();
        List<Result> results = new ArrayList<>();
        for (long id : ids) {
            Setup s = load(id).orElse(null);
            if (s == null) continue;
            long run = jdbc.sql("""
                            INSERT INTO integration_run (setup_id, attempt_id, status, log_path, started_at)
                            VALUES (:s, :a, 'RUNNING', :log, now()) RETURNING id""")
                    .param("s", id).param("a", attemptId).param("log", log.toString()).query(Long.class).single();
            Result result = candidate == null ? notRun(run, s)
                    : tester.run(new IntegrationTester.Request(run, s.id(), s.name(), s.version(), s.required(), s.config(), candidate, log, heartbeat));
            finish(result);
            results.add(result);
            heartbeat.run();
        }
        return results;
    }

    /** Whether an enabled setup includes the repository. */
    public boolean covers(long repositoryId) {
        return jdbc.sql("SELECT count(*) FROM integration_setup WHERE enabled AND config @> :match::jsonb")
                .param("match", "{\"services\":[{\"repositoryId\":" + repositoryId + "}]}").query(Integer.class).single() > 0;
    }

    private static Result notRun(long run, Setup s) {
        List<Check> checks = s.config().handshakes().stream().map(h -> new Check(h.name(), h.service(), h.method() + " " + h.path(),
                "NOT_RUN", h.expectedStatus(), null, List.of(), null, 0)).toList();
        return new Result(run, s.id(), s.name(), s.version(), s.required(), "NOT_RUN", null,
                "Skipped because the upgrade did not pass its own checks first.", List.of(), checks, null, null, List.of(), 0);
    }

    private void finish(Result r) {
        jdbc.sql("UPDATE integration_run SET status = :s, result = :r::jsonb, completed_at = now() WHERE id = :id")
                .param("s", r.status()).param("r", json.writeValueAsString(r)).param("id", r.runId()).update();
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "This integration test does not exist.");
    }
}
