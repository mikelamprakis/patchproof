package dev.patchproof.web;

import dev.patchproof.report.Markdown;
import dev.patchproof.scan.RunCoordinator;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/** Remediation attempts, their logs, retry, and the run reports. */
@RestController
public class RemediationController {

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final RunCoordinator coordinator;
    private final LogFiles logs;

    public RemediationController(JdbcClient jdbc, ObjectMapper json, RunCoordinator coordinator,
                                 LogFiles logs) {
        this.jdbc = jdbc;
        this.json = json;
        this.coordinator = coordinator;
        this.logs = logs;
    }

    @GetMapping("/api/scans/{runId}/attempts")
    public List<Map<String, Object>> attempts(@PathVariable long runId) {
        return jdbc.sql("""
                        SELECT a.id, a.repository_id, r.full_name AS repository, a.status, a.outcome, a.base_commit,
                               a.branch, a.patch_commit, NULLIF(a.plan::text, '{}') AS plan_json,
                               NULLIF(a.verification::text, '{}') AS verification_json,
                               NULLIF(a.build::text, '{}') AS build_json, a.repair::text AS repair_json, a.error,
                               (SELECT json_agg(i.result ORDER BY i.id) FROM integration_run i
                                WHERE i.attempt_id = a.id AND i.result IS NOT NULL)::text AS integration_json,
                               a.attempts, a.created_at, a.started_at, a.completed_at,
                               (a.log_path IS NOT NULL AND (a.patch_commit IS NOT NULL OR a.outcome = 'FAILED')) AS has_log,
                               pr.number AS pr_number, pr.url AS pr_url, pr.draft AS pr_draft, pr.head_sha AS pr_head_sha
                        FROM remediation_attempt a
                        JOIN repository r ON r.id = a.repository_id
                        LEFT JOIN pull_request pr ON pr.id = a.pull_request_id
                        WHERE a.scan_run_id = :run ORDER BY r.full_name""")
                .param("run", runId).query(Rows.mapper(json)).list();
    }

    /** The tail of the attempt's log (clone, resolution and build output) as plain text. */
    @GetMapping(value = "/api/attempts/{id}/log", produces = "text/plain;charset=UTF-8")
    public ResponseEntity<String> log(@PathVariable long id) throws IOException {
        String stored = jdbc.sql("SELECT log_path FROM remediation_attempt WHERE id = :id").param("id", id)
                .query(String.class).optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return logs.tail(stored);
    }

    @PostMapping("/api/attempts/{id}/retry")
    @org.springframework.web.bind.annotation.ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> retry(@PathVariable long id) {
        return Map.of("scanRunId", coordinator.retryAttempt(id));
    }

    @GetMapping("/api/scans/{runId}/reports/{kind}")
    public Map<String, Object> report(@PathVariable long runId, @PathVariable String kind) {
        String k = kind.toUpperCase(Locale.ROOT);
        if (!List.of("SUMMARY", "FAILURES").contains(k)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return jdbc.sql("SELECT markdown, created_at FROM run_report WHERE scan_run_id = :run AND kind = :kind")
                .param("run", runId).param("kind", k)
                .query((rs, n) -> Map.<String, Object>of("kind", k, "markdown", rs.getString(1),
                        "html", Markdown.toHtml(rs.getString(1)), "createdAt", rs.getTimestamp(2).toInstant()))
                .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }
}
