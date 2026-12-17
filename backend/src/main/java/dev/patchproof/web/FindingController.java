package dev.patchproof.web;

import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/findings")
public class FindingController {

    /** Findings with advisory facts, every alias in the canonical group, and the latest dependency paths. */
    private static final String SELECT = """
            SELECT f.id, f.repository_id, r.full_name AS repository, f.canonical_advisory_id AS advisory_id,
                   f.ecosystem, f.package_name, f.version, f.status, f.origin, f.fixed_versions::text AS fixed_versions_json,
                   f.first_seen_at, f.first_seen_scan_id, f.last_seen_at, f.resolved_at,
                   fs.commit_sha AS first_seen_commit, ls.commit_sha AS last_seen_commit,
                   a.summary, a.published, a.modified AS advisory_modified,
                   a.raw -> 'database_specific' ->> 'severity' AS severity,
                   a.severity::text AS severity_scores_json,
                   'https://osv.dev/vulnerability/' || f.canonical_advisory_id AS advisory_url,
                   (SELECT json_agg(DISTINCT x ORDER BY x) FROM (
                        SELECT al.alias AS x FROM advisory g JOIN advisory_alias al ON al.advisory_id = g.id
                        WHERE g.canonical_id = f.canonical_advisory_id
                        UNION SELECT g.id FROM advisory g
                        WHERE g.canonical_id = f.canonical_advisory_id AND g.id <> f.canonical_advisory_id) ids
                   )::text AS aliases_json,
                   (SELECT json_agg(json_build_object('project', o.project_dir, 'module', o.module, 'scope', o.scope, 'direct', o.direct,
                                                      'path', o.path) ORDER BY o.direct DESC, jsonb_array_length(o.path))
                    FROM finding_occurrence o
                    WHERE o.finding_id = f.id AND o.snapshot_id = f.last_seen_snapshot_id)::text AS paths_json
            FROM finding f
            JOIN repository r ON r.id = f.repository_id
            LEFT JOIN advisory a ON a.id = f.canonical_advisory_id
            JOIN dependency_snapshot fs ON fs.id = f.first_seen_snapshot_id
            JOIN dependency_snapshot ls ON ls.id = f.last_seen_snapshot_id
            """;

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public FindingController(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @GetMapping
    public List<Map<String, Object>> list(@RequestParam(required = false) Long repositoryId,
                                          @RequestParam(required = false) String status) {
        return jdbc.sql(SELECT + """
                        WHERE (CAST(:repo AS BIGINT) IS NULL OR f.repository_id = :repo)
                          AND (CAST(:status AS TEXT) IS NULL OR f.status = :status)
                        ORDER BY f.status DESC, f.first_seen_at DESC, f.id DESC""")
                .param("repo", repositoryId).param("status", status == null || status.isBlank() ? null : status)
                .query(Rows.mapper(json)).list();
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable long id) {
        Map<String, Object> finding = jdbc.sql(SELECT + " WHERE f.id = :id").param("id", id)
                .query(Rows.mapper(json)).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        finding.put("events", jdbc.sql("""
                        SELECT id, scan_run_id, type, detail::text AS detail_json, at
                        FROM finding_event WHERE finding_id = :id ORDER BY at, id""")
                .param("id", id).query(Rows.mapper(json)).list());
        finding.put("advisories", jdbc.sql("""
                        SELECT id, summary, details, published, modified, withdrawn, refs::text AS references_json
                        FROM advisory WHERE canonical_id = :c ORDER BY id""")
                .param("c", finding.get("advisoryId")).query(Rows.mapper(json)).list());
        return finding;
    }
}
