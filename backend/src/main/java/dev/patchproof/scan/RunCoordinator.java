package dev.patchproof.scan;

import dev.patchproof.jobs.JobQueue;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Moves a run through its phases: detection, then (when requested) one independent remediation job per
 * repository, then reports and email, then the final status. Only one patch attempt per repository can be active
 * across all runs and triggers, so overlapping runs never create competing branches or PRs.
 */
@Component
public class RunCoordinator {

    public static final String REMEDIATE_JOB = "REMEDIATE";
    public static final String REPORT_JOB = "RUN_REPORT";

    private final JdbcClient jdbc;
    private final JobQueue jobs;

    public RunCoordinator(JdbcClient jdbc, JobQueue jobs) {
        this.jdbc = jdbc;
        this.jobs = jobs;
    }

    /** Finding events that are new actionable work: a vulnerability appeared (again) or a fix became available. */
    public static final List<String> ACTIONABLE_EVENTS = List.of("OPENED", "REOPENED", "FIX_ANNOUNCED");

    /**
     * Detection is done. What follows depends on the trigger:
     * <ul>
     *   <li>MANUAL: remediate every repository when asked to, else finish (the dashboard shows the result).</li>
     *   <li>SCHEDULED: remediate every repository when configured, then always report and email.</li>
     *   <li>CONTINUOUS: stay quiet unless the run found new actionable work; then remediate only the repositories
     *       with new work (when configured), report and email.</li>
     * </ul>
     */
    @Transactional
    public void detectionFinished(long runId) {
        var run = jdbc.sql("SELECT remediate, trigger FROM scan_run WHERE id = :id FOR UPDATE").param("id", runId)
                .query((rs, n) -> Map.entry(rs.getBoolean(1), rs.getString(2))).single();
        boolean remediate = run.getKey();
        String trigger = run.getValue();

        List<Long> only = null;   // null: every repository in the run
        if (trigger.equals("CONTINUOUS")) {
            only = jdbc.sql("""
                            SELECT DISTINCT f.repository_id FROM finding_event e JOIN finding f ON f.id = e.finding_id
                            WHERE e.scan_run_id = :run AND e.type IN (:types) AND f.status = 'OPEN'
                            ORDER BY 1""")
                    .param("run", runId).param("types", ACTIONABLE_EVENTS).query(Long.class).list();
            if (only.isEmpty()) {
                int incomplete = jdbc.sql("""
                                SELECT count(*) FROM scan_repo
                                WHERE scan_run_id = :run AND status IN ('INCOMPLETE', 'FAILED')""")
                        .param("run", runId).query(Integer.class).single();
                String notice = incomplete == 0 ? "No new actionable work: no email sent"
                        : "Detection incomplete (previous findings kept) and nothing new found: no email sent";
                jdbc.sql("UPDATE scan_run SET notice = :n WHERE id = :id").param("n", notice).param("id", runId).update();
                finalizeRun(runId);
                return;
            }
        }
        if (!remediate) {
            if (trigger.equals("MANUAL")) {
                finalizeRun(runId);
            } else {
                maybeReport(runId);   // scheduled report, or continuous alert about the new findings
            }
            return;
        }
        jdbc.sql("UPDATE scan_run SET stage = 'REMEDIATE' WHERE id = :id").param("id", runId).update();
        var repos = jdbc.sql("""
                        SELECT sr.repository_id, sr.snapshot_id, d.commit_sha FROM scan_repo sr
                        JOIN dependency_snapshot d ON d.id = sr.snapshot_id
                        WHERE sr.scan_run_id = :run AND sr.status IN ('COMPLETED', 'INCOMPLETE')
                          AND (:all OR sr.repository_id IN (:only))
                          AND NOT EXISTS (SELECT 1 FROM remediation_attempt a
                                          WHERE a.scan_run_id = :run AND a.repository_id = sr.repository_id)
                        ORDER BY sr.repository_id""")
                .param("run", runId).param("all", only == null).param("only", only == null ? List.of(-1L) : only)
                .query((rs, n) -> new Object[] {rs.getLong(1), rs.getLong(2), rs.getString(3)}).list();
        for (Object[] r : repos) {
            var id = jdbc.sql("""
                            INSERT INTO remediation_attempt (scan_run_id, repository_id, snapshot_id, status, base_commit)
                            VALUES (:run, :repo, :snap, 'PENDING', :sha)
                            ON CONFLICT (repository_id) WHERE status <> 'DONE' DO NOTHING
                            RETURNING id""")
                    .param("run", runId).param("repo", r[0]).param("snap", r[1]).param("sha", r[2])
                    .query(Long.class).optional();
            if (id.isPresent()) {
                jobs.enqueue(REMEDIATE_JOB, "{\"attemptId\":" + id.get() + "}", "remediate:" + id.get(), 3);
            } else {
                Long active = jdbc.sql("""
                                SELECT scan_run_id FROM remediation_attempt WHERE repository_id = :repo AND status <> 'DONE'""")
                        .param("repo", r[0]).query(Long.class).optional().orElse(null);
                jdbc.sql("""
                                INSERT INTO remediation_attempt (scan_run_id, repository_id, snapshot_id, status, outcome,
                                                                 base_commit, error, completed_at)
                                VALUES (:run, :repo, :snap, 'DONE', 'SKIPPED', :sha, :error, now())""")
                        .param("run", runId).param("repo", r[0]).param("snap", r[1]).param("sha", r[2])
                        .param("error", "a patch attempt for this repository is already active in run #" + active)
                        .update();
            }
        }
        maybeReport(runId);
    }

    /** Called when an attempt reaches DONE; the last one triggers reporting. */
    @Transactional
    public void attemptFinished(long runId) {
        jdbc.sql("SELECT id FROM scan_run WHERE id = :id FOR UPDATE").param("id", runId).query(Long.class).single();
        maybeReport(runId);
    }

    private void maybeReport(long runId) {
        int active = jdbc.sql("SELECT count(*) FROM remediation_attempt WHERE scan_run_id = :run AND status <> 'DONE'")
                .param("run", runId).query(Integer.class).single();
        if (active == 0) {
            jdbc.sql("UPDATE scan_run SET stage = 'REPORT' WHERE id = :id").param("id", runId).update();
            jobs.enqueue(REPORT_JOB, "{\"scanRunId\":" + runId + "}", "run-report:" + runId, 5);
        }
    }

    /** Re-runs a failed or skipped attempt in its original run; reports are regenerated afterwards. */
    @Transactional
    public long retryAttempt(long attemptId) {
        var attempt = jdbc.sql("SELECT scan_run_id, status, outcome FROM remediation_attempt WHERE id = :id FOR UPDATE")
                .param("id", attemptId).query((rs, n) -> Map.of("run", rs.getLong(1), "status", rs.getString(2),
                        "outcome", rs.getString(3) == null ? "" : rs.getString(3)))
                .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!List.of("FAILED", "SKIPPED").contains((String) attempt.get("outcome"))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "only failed or skipped attempts can be retried");
        }
        try {
            jdbc.sql("""
                            UPDATE remediation_attempt SET status = 'PENDING', outcome = NULL, error = NULL, completed_at = NULL
                            WHERE id = :id""").param("id", attemptId).update();
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "another patch attempt for this repository is active");
        }
        long runId = (Long) attempt.get("run");
        jdbc.sql("UPDATE scan_run SET status = 'RUNNING', stage = 'REMEDIATE', completed_at = NULL WHERE id = :id")
                .param("id", runId).update();
        jobs.enqueue(REMEDIATE_JOB, "{\"attemptId\":" + attemptId + "}", "remediate:" + attemptId, 3);
        return runId;
    }

    /** Final status: INCOMPLETE when detection was partial or any remediation attempt failed. */
    @Transactional
    public void finalizeRun(long runId) {
        int problems = jdbc.sql("""
                        SELECT (SELECT count(*) FROM scan_repo WHERE scan_run_id = :run AND status IN ('INCOMPLETE', 'FAILED'))
                             + (SELECT count(*) FROM remediation_attempt WHERE scan_run_id = :run AND outcome = 'FAILED')""")
                .param("run", runId).query(Integer.class).single();
        jdbc.sql("UPDATE scan_run SET status = :s, stage = 'DONE', completed_at = now() WHERE id = :id")
                .param("s", problems == 0 ? "COMPLETED" : "INCOMPLETE").param("id", runId).update();
    }
}
