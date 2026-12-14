package dev.patchproof.scan;

import dev.patchproof.jobs.JobQueue;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/** Creates scan runs. The same run model serves manual, scheduled and continuous triggers. */
@Service
public class ScanService {

    public static final String JOB_TYPE = "SCAN_RUN";

    private final JdbcClient jdbc;
    private final JobQueue jobs;
    private final ObjectMapper json;

    public ScanService(JdbcClient jdbc, JobQueue jobs, ObjectMapper json) {
        this.jdbc = jdbc;
        this.jobs = jobs;
        this.json = json;
    }

    /**
     * Queues a scan of the given repositories (all enabled repositories when empty) against their current
     * default-branch snapshot. Repositories without an uploaded inventory are recorded as SKIPPED.
     */
    @Transactional
    public long request(String trigger, List<Long> repositoryIds, String requestedBy) {
        return request(trigger, repositoryIds, requestedBy, false);
    }

    /** With remediate, detection is followed by one patch attempt per repository, reports and the operator email. */
    @Transactional
    public long request(String trigger, List<Long> repositoryIds, String requestedBy, boolean remediate) {
        return request(trigger, null, repositoryIds, requestedBy, remediate, null);
    }

    /**
     * @param triggerId  the scheduled or continuous trigger that started the run, if any
     * @param recipients who gets this run's email; null means the configured operator recipients
     */
    @Transactional
    public long request(String trigger, Long triggerId, List<Long> repositoryIds, String requestedBy, boolean remediate,
                        List<String> recipients) {
        boolean all = repositoryIds == null || repositoryIds.isEmpty();
        var repos = jdbc.sql("""
                        SELECT id, current_snapshot_id FROM repository
                        WHERE enabled AND (:all OR id IN (:ids)) ORDER BY id""")
                .param("all", all).param("ids", all ? List.of(-1L) : repositoryIds)
                .query((rs, n) -> {
                    long snap = rs.getLong("current_snapshot_id");
                    return new long[] {rs.getLong("id"), rs.wasNull() ? -1 : snap};
                }).list();
        if (repos.isEmpty()) {
            throw new IllegalArgumentException("no enabled repositories to scan");
        }
        long runId = jdbc.sql("""
                        INSERT INTO scan_run (trigger, trigger_id, status, requested_by, remediate, recipients)
                        VALUES (:t, :trigger, 'QUEUED', :by, :remediate, :recipients::jsonb) RETURNING id""")
                .param("t", trigger).param("trigger", triggerId).param("by", requestedBy).param("remediate", remediate)
                .param("recipients", recipients == null ? null : json.writeValueAsString(recipients)).query(Long.class).single();
        for (long[] r : repos) {
            boolean hasSnapshot = r[1] > 0;
            jdbc.sql("""
                            INSERT INTO scan_repo (scan_run_id, repository_id, snapshot_id, status, note)
                            VALUES (:run, :repo, :snap, :status, :note)""")
                    .param("run", runId).param("repo", r[0]).param("snap", hasSnapshot ? r[1] : null)
                    .param("status", hasSnapshot ? "PENDING" : "SKIPPED")
                    .param("note", hasSnapshot ? null : "no default-branch dependency inventory uploaded yet")
                    .update();
        }
        jobs.enqueue(JOB_TYPE, "{\"scanRunId\":" + runId + "}", "scan-run:" + runId, 3);
        return runId;
    }
}
