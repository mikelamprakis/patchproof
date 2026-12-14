package dev.patchproof.scan;

import dev.patchproof.advisory.AdvisorySync;
import dev.patchproof.advisory.OsvClient;
import dev.patchproof.advisory.OsvClient.VulnRef;
import dev.patchproof.advisory.PackageKey;
import dev.patchproof.jobs.JobHandler;
import dev.patchproof.jobs.JobQueue;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Runs one scan: LOOKUP (deduplicated OSV batch queries across all repositories in the run), ADVISORIES
 * (fetch full records that are new or modified), RECONCILE (per repository, each in its own transaction so a
 * failure in one repository does not block the others). Safe to re-run after a crash: completed repositories
 * are skipped.
 */
@Component
public class ScanJobHandler implements JobHandler {

    private static final Logger log = LoggerFactory.getLogger(ScanJobHandler.class);

    private record PendingRepo(long repoId, long snapshotId) {}

    private final JdbcClient jdbc;
    private final OsvClient osv;
    private final AdvisorySync advisorySync;
    private final RunCoordinator coordinator;
    private final FindingReconciler reconciler;
    private final ObjectMapper json;

    public ScanJobHandler(JdbcClient jdbc, OsvClient osv, AdvisorySync advisorySync, FindingReconciler reconciler,
                          ObjectMapper json, RunCoordinator coordinator) {
        this.jdbc = jdbc;
        this.osv = osv;
        this.advisorySync = advisorySync;
        this.coordinator = coordinator;
        this.reconciler = reconciler;
        this.json = json;
    }

    @Override
    public String type() {
        return ScanService.JOB_TYPE;
    }

    @Override
    public void handle(JobQueue.Job job, Runnable heartbeat) {
        long runId = json.readTree(job.payload()).get("scanRunId").asLong();
        String status = jdbc.sql("SELECT status FROM scan_run WHERE id = :id").param("id", runId)
                .query(String.class).single();
        if (!status.equals("QUEUED") && !status.equals("RUNNING")) return;

        jdbc.sql("""
                        UPDATE scan_run SET status = 'RUNNING', stage = 'LOOKUP', started_at = COALESCE(started_at, now())
                        WHERE id = :id""").param("id", runId).update();
        List<PendingRepo> pending = jdbc.sql("""
                        SELECT repository_id, snapshot_id FROM scan_repo
                        WHERE scan_run_id = :run AND status = 'PENDING' ORDER BY repository_id""")
                .param("run", runId)
                .query((rs, n) -> new PendingRepo(rs.getLong(1), rs.getLong(2))).list();

        // LOOKUP: every distinct package version across the run, queried once.
        List<PackageKey> packages = pending.isEmpty() ? List.of() : jdbc.sql("""
                        SELECT DISTINCT ecosystem, name, version FROM snapshot_package
                        WHERE snapshot_id IN (:snaps) ORDER BY 1, 2, 3""")
                .param("snaps", pending.stream().map(PendingRepo::snapshotId).toList())
                .query((rs, n) -> new PackageKey(rs.getString(1), rs.getString(2), rs.getString(3))).list();
        OsvClient.BatchOutcome outcome = osv.queryAll(packages);
        recordLookups(outcome);
        jdbc.sql("UPDATE scan_run SET stage = 'ADVISORIES', packages_total = :t, packages_failed = :f WHERE id = :id")
                .param("t", packages.size()).param("f", outcome.failed().size()).param("id", runId).update();
        heartbeat.run();

        // ADVISORIES: fetch full records only for ids that are new or whose `modified` moved on.
        var loaded = advisorySync.sync(outcome.results());
        jdbc.sql("UPDATE scan_run SET stage = 'RECONCILE' WHERE id = :id").param("id", runId).update();
        heartbeat.run();

        // RECONCILE: per repository, isolated.
        for (PendingRepo repo : pending) {
            try {
                reconciler.reconcile(runId, repo.repoId(), repo.snapshotId(), outcome.results(), outcome.failed(),
                        loaded);
            } catch (RuntimeException e) {
                log.error("Scan {} failed for repository {}", runId, repo.repoId(), e);
                jdbc.sql("""
                                UPDATE scan_repo SET status = 'FAILED', note = :note, completed_at = now()
                                WHERE scan_run_id = :run AND repository_id = :repo""")
                        .param("note", "reconcile failed: " + e.getClass().getSimpleName())
                        .param("run", runId).param("repo", repo.repoId()).update();
            }
            heartbeat.run();
        }
        finish(runId);
    }

    @Override
    public void onPermanentFailure(JobQueue.Job job, Exception cause) {
        long runId = json.readTree(job.payload()).get("scanRunId").asLong();
        jdbc.sql("""
                        UPDATE scan_run SET status = 'FAILED', completed_at = now(), error = :error WHERE id = :id""")
                .param("error", cause.getClass().getSimpleName() + ": " + cause.getMessage()).param("id", runId)
                .update();
    }

    /** Detection is done: either finish the run or hand it to remediation (which finishes it later). */
    private void finish(long runId) {
        coordinator.detectionFinished(runId);
    }

    private void recordLookups(OsvClient.BatchOutcome outcome) {
        for (var e : outcome.results().entrySet()) {
            List<Map<String, String>> vulns = new ArrayList<>();
            for (VulnRef r : e.getValue()) {
                vulns.add(Map.of("id", r.id(), "modified", r.modified() == null ? "" : r.modified().toString()));
            }
            jdbc.sql("""
                            INSERT INTO osv_lookup (ecosystem, name, version, vulns, queried_at)
                            VALUES (:eco, :name, :version, :vulns::jsonb, now())
                            ON CONFLICT (ecosystem, name, version)
                            DO UPDATE SET vulns = EXCLUDED.vulns, queried_at = EXCLUDED.queried_at""")
                    .param("eco", e.getKey().ecosystem()).param("name", e.getKey().name())
                    .param("version", e.getKey().version()).param("vulns", json.writeValueAsString(vulns))
                    .update();
        }
    }
}
