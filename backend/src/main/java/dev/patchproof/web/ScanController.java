package dev.patchproof.web;

import dev.patchproof.scan.ScanService;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/scans")
public class ScanController {

    public record ScanRequest(List<Long> repositoryIds) {}

    private static final String SELECT = """
            SELECT s.id, s.trigger, s.status, s.stage, s.requested_by, s.requested_at, s.started_at, s.completed_at,
                   s.packages_total, s.packages_failed, s.error,
                   (SELECT json_agg(json_build_object(
                        'repositoryId', sr.repository_id, 'repository', r.full_name, 'status', sr.status,
                        'commitSha', d.commit_sha, 'findingsOpen', sr.findings_open, 'findingsNew', sr.findings_new,
                        'findingsResolved', sr.findings_resolved, 'note', sr.note, 'completedAt', sr.completed_at)
                        ORDER BY r.full_name)
                    FROM scan_repo sr JOIN repository r ON r.id = sr.repository_id
                    LEFT JOIN dependency_snapshot d ON d.id = sr.snapshot_id
                    WHERE sr.scan_run_id = s.id)::text AS repositories_json
            FROM scan_run s
            """;

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final ScanService scans;

    public ScanController(JdbcClient jdbc, ObjectMapper json, ScanService scans) {
        this.jdbc = jdbc;
        this.json = json;
        this.scans = scans;
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        return jdbc.sql(SELECT + " ORDER BY s.id DESC LIMIT 50").query(Rows.mapper(json)).list();
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable long id) {
        return jdbc.sql(SELECT + " WHERE s.id = :id").param("id", id).query(Rows.mapper(json)).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> start(@RequestBody(required = false) ScanRequest request, Principal operator) {
        long id = scans.request("MANUAL", request == null ? null : request.repositoryIds(), operator.getName());
        return get(id);
    }
}
