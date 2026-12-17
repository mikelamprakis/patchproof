package dev.patchproof.web;

import dev.patchproof.inventory.ManualInventory;
import dev.patchproof.repository.Projects;
import dev.patchproof.repository.RepositoryService;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/repositories")
public class RepositoryController {

    public record RegisterRequest(String fullName, String defaultBranch, String cloneUrl, String buildCommand) {}

    /** projectDir: cover only this folder ("" = root); null = find every project. */
    public record SettingsRequest(String cloneUrl, String buildCommand, String projectDir, Boolean aiRepair) {}

    private static final String LIST_SQL = """
            SELECT r.id, r.full_name, r.default_branch, r.enabled, r.clone_url, r.build_command, r.source, r.removed_at,
                   r.inventory_status, r.inventory_note, r.inventory_checked_at, r.ai_repair,
                   r.project_dir,
                   (SELECT json_agg(json_build_object('dir', p.dir, 'ecosystem', p.ecosystem, 'enabled', p.enabled,
                                'buildCommand', p.build_command, 'status', p.status, 'note', p.note,
                                'packages', (SELECT count(*) FROM snapshot_module m JOIN snapshot_package sp ON sp.module_id = m.id
                                             WHERE m.snapshot_id = r.current_snapshot_id AND m.project_dir = p.dir
                                               AND m.ecosystem = p.ecosystem))
                                ORDER BY array_position(ARRAY['Maven', 'npm', 'PyPI'], p.ecosystem),
                                         length(p.dir) - length(replace(p.dir, '/', '')) + (p.dir <> '')::int, p.dir)
                    FROM repository_project p WHERE p.repository_id = r.id AND p.present)::text AS projects_json,
                   s.id AS snapshot_id, s.ecosystem, s.commit_sha, s.ref, s.imported_at, s.module_count, s.package_count,
                   (SELECT count(*) FROM finding f WHERE f.repository_id = r.id AND f.status = 'OPEN') AS open_findings,
                   (SELECT count(*) FROM finding f WHERE f.repository_id = r.id AND f.status = 'OPEN'
                        AND jsonb_array_length(f.fixed_versions) > 0) AS fixable_findings,
                   last.status AS last_scan_status, last.completed_at AS last_scanned_at, last.scan_run_id AS last_scan_id
            FROM repository r
            LEFT JOIN dependency_snapshot s ON s.id = r.current_snapshot_id
            LEFT JOIN LATERAL (
                SELECT sr.status, sr.completed_at, sr.scan_run_id FROM scan_repo sr
                WHERE sr.repository_id = r.id AND sr.completed_at IS NOT NULL
                ORDER BY sr.completed_at DESC LIMIT 1) last ON TRUE
            """;

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final RepositoryService repositories;
    private final dev.patchproof.github.InstallationSync sync;
    private final Projects projects;
    private final ManualInventory manualInventory;

    public RepositoryController(JdbcClient jdbc, ObjectMapper json, RepositoryService repositories,
                                dev.patchproof.github.InstallationSync sync, Projects projects, ManualInventory manualInventory) {
        this.projects = projects;
        this.manualInventory = manualInventory;
        this.sync = sync;
        this.jdbc = jdbc;
        this.json = json;
        this.repositories = repositories;
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        return jdbc.sql(LIST_SQL + " ORDER BY r.full_name").query(Rows.mapper(json)).list();
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable long id) {
        Map<String, Object> repo = jdbc.sql(LIST_SQL + " WHERE r.id = :id").param("id", id)
                .query(Rows.mapper(json)).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        repo.put("snapshots", jdbc.sql("""
                        SELECT id, commit_sha, ref, source, module_count, package_count, imported_at,
                               (SELECT json_agg(coordinates ORDER BY coordinates) FROM snapshot_module
                                WHERE snapshot_id = s.id)::text AS modules_json
                        FROM dependency_snapshot s WHERE repository_id = :id ORDER BY imported_at DESC LIMIT 20""")
                .param("id", id).query(Rows.mapper(json)).list());
        return repo;
    }

    /** Registers a repository and returns its CI ingest token. The token is shown only once. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> register(@RequestBody RegisterRequest request) {
        var registered = repositories.register(request.fullName(), request.defaultBranch(),
                request.cloneUrl(), request.buildCommand());
        return Map.of("repository", registered.repository(), "ingestToken", registered.ingestToken());
    }

    @PutMapping("/{id}/settings")
    public Map<String, Object> updateSettings(@PathVariable long id, @RequestBody SettingsRequest request) {
        repositories.updateSettings(id, request.cloneUrl(), request.buildCommand(), request.projectDir(), request.aiRepair());
        sync.refreshNow(id);   // app repositories: re-inventory with the new settings (no-op for manual ones)
        return get(id);
    }

    public record ProjectsRequest(List<Projects.Change> projects) {}

    /** Which projects of the repository are covered, and how each is built. A changed selection takes a new inventory. */
    @PutMapping("/{id}/projects")
    public Map<String, Object> updateProjects(@PathVariable long id, @RequestBody ProjectsRequest request) {
        get(id);
        if (projects.update(id, request.projects()) && !sync.refreshNow(id)) manualInventory.request(id);
        return get(id);
    }

    public record AiRepairRequest(boolean enabled) {}

    /** Opts a repository in or out of the AI repair of broken builds. Unlike settings, no re-inventory. */
    @PutMapping("/{id}/ai-repair")
    public Map<String, Object> setAiRepair(@PathVariable long id, @RequestBody AiRepairRequest request) {
        int updated = jdbc.sql("UPDATE repository SET ai_repair = :on WHERE id = :id")
                .param("on", request.enabled()).param("id", id).update();
        if (updated == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return get(id);
    }

    @PostMapping("/{id}/ingest-token")
    public Map<String, Object> rotateToken(@PathVariable long id) {
        return Map.of("ingestToken", repositories.rotateToken(id));
    }
}
