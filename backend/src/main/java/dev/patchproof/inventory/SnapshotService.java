package dev.patchproof.inventory;

import dev.patchproof.repository.Projects;
import dev.patchproof.repository.Projects.Key;
import dev.patchproof.repository.Projects.Project;
import dev.patchproof.repository.RepositoryService.Repo;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import dev.patchproof.trigger.TriggerService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Stores resolved dependency inventories as immutable snapshots pinned to an exact commit. */
@Service
public class SnapshotService {

    private static final Pattern COMMIT = Pattern.compile("[0-9a-f]{40}([0-9a-f]{24})?");

    /** otherProjects: the repository has projects this import says nothing about. */
    public record ImportResult(long snapshotId, boolean created, boolean current, int modules, int packages, boolean otherProjects) {}

    private final MavenTreeParser parser;
    private final JdbcClient jdbc;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper json;
    private final ObjectProvider<TriggerService> triggers;
    private final Projects projects;

    public SnapshotService(MavenTreeParser parser, JdbcClient jdbc, JdbcTemplate jdbcTemplate, ObjectMapper json,
                           ObjectProvider<TriggerService> triggers, Projects projects) {
        this.projects = projects;
        this.parser = parser;
        this.jdbc = jdbc;
        this.jdbcTemplate = jdbcTemplate;
        this.json = json;
        this.triggers = triggers;
    }

    /** One project's resolved modules. commit: where they were resolved, when that is not the snapshot's commit. */
    public record ProjectModules(Key project, String commit, List<ParsedModule> modules) {}

    /**
     * Imports a Maven multi-module tree. Uploading the same tree for the same commit again is idempotent.
     * Uploads for the repository's default branch become its current inventory; the repository's other projects keep
     * their last known dependencies until PatchProof has read them at the new commit.
     *
     * @param dir the Maven project's folder, or null for the repository's first Maven project
     */
    @Transactional
    public ImportResult importMaven(Repo repo, String commitSha, String ref, List<JsonNode> moduleTrees, String dir) {
        List<ParsedModule> modules = parser.parse(moduleTrees);
        List<Project> covered = projects.covered(repo.id());
        String folder = dir != null ? ProjectLocator.validDir(dir)
                : covered.stream().filter(p -> p.ecosystem().equals(MavenTreeParser.ECOSYSTEM)).map(Project::dir).findFirst()
                .orElseGet(() -> jdbc.sql("SELECT COALESCE(project_dir, '') FROM repository WHERE id = :id").param("id", repo.id())
                        .query(String.class).single());
        Key key = new Key(folder, MavenTreeParser.ECOSYSTEM);
        List<ProjectModules> all = new ArrayList<>(List.of(new ProjectModules(key, null, modules)));
        boolean others = false;
        if (normalizeRef(ref).equals("refs/heads/" + repo.defaultBranch())) {
            for (Project p : covered) {
                Key other = new Key(p.dir(), p.ecosystem());
                if (other.equals(key)) continue;
                others = true;
                current(repo.id(), other, sha(commitSha)).ifPresent(all::add);
            }
            projects.add(repo.id(), key, true);
            projects.status(repo.id(), key, "OK", null);
        }
        ImportResult result = importProjects(repo, commitSha, ref, all, "CI_UPLOAD");
        return new ImportResult(result.snapshotId(), result.created(), result.current(), result.modules(), result.packages(), others);
    }

    /** What the repository's current snapshot says about one project, for use in a snapshot of the given commit. */
    public Optional<ProjectModules> current(long repoId, Key project, String forCommit) {
        Map<String, List<ParsedPackage>> modules = new LinkedHashMap<>();
        String[] commit = {null};
        jdbc.sql("""
                        SELECT m.coordinates, COALESCE(m.resolved_commit, s.commit_sha) AS commit, p.name, p.version, p.scope, p.type,
                               p.classifier, p.optional, p.direct, p.depth, p.path::text AS path
                        FROM repository r JOIN dependency_snapshot s ON s.id = r.current_snapshot_id
                        JOIN snapshot_module m ON m.snapshot_id = s.id LEFT JOIN snapshot_package p ON p.module_id = m.id
                        WHERE r.id = :repo AND m.project_dir = :dir AND m.ecosystem = :eco ORDER BY m.id, p.id""")
                .param("repo", repoId).param("dir", project.dir()).param("eco", project.ecosystem())
                .query(rs -> {
                    commit[0] = rs.getString("commit");
                    var packages = modules.computeIfAbsent(rs.getString("coordinates"), k -> new ArrayList<>());
                    if (rs.getString("name") == null) return;
                    List<String> path = new ArrayList<>();
                    json.readTree(rs.getString("path")).forEach(x -> path.add(x.asString()));
                    packages.add(new ParsedPackage(rs.getString("name"), rs.getString("version"), rs.getString("scope"), rs.getString("type"),
                            rs.getString("classifier"), rs.getBoolean("optional"), rs.getBoolean("direct"), rs.getInt("depth"), path));
                });
        if (modules.isEmpty()) return Optional.empty();
        return Optional.of(new ProjectModules(project, commit[0].equals(forCommit) ? null : commit[0],
                modules.entrySet().stream().map(e -> new ParsedModule(e.getKey(), e.getValue())).toList()));
    }

    /** @param source CI_UPLOAD (pushed by the repository's CI) or PATCHPROOF (resolved by PatchProof itself) */
    @Transactional
    public ImportResult importProjects(Repo repo, String commitSha, String ref, List<ProjectModules> projects, String source) {
        String sha = sha(commitSha);
        String normalizedRef = normalizeRef(ref);
        String hash = contentHash(projects);
        boolean isDefaultBranch = normalizedRef.equals("refs/heads/" + repo.defaultBranch());
        int moduleCount = projects.stream().mapToInt(p -> p.modules().size()).sum();
        int packageCount = projects.stream().flatMap(p -> p.modules().stream()).mapToInt(m -> m.packages().size()).sum();

        var existing = jdbc.sql("""
                        SELECT id FROM dependency_snapshot
                        WHERE repository_id = :repo AND commit_sha = :sha AND content_hash = :hash""")
                .param("repo", repo.id()).param("sha", sha).param("hash", hash).query(Long.class).optional();
        if (existing.isPresent()) {
            if (isDefaultBranch) setCurrent(repo.id(), existing.get());
            return new ImportResult(existing.get(), false, isDefaultBranch, moduleCount, packageCount, false);
        }

        // The snapshot's own ecosystem is the one of its main project; modules and packages carry theirs.
        String main = projects.stream().map(ProjectModules::project).min(Projects.order()).orElseThrow().ecosystem();
        long snapshotId = jdbc.sql("""
                        INSERT INTO dependency_snapshot
                            (repository_id, ecosystem, commit_sha, ref, source, content_hash, module_count, package_count)
                        VALUES (:repo, :eco, :sha, :ref, :source, :hash, :modules, :packages)
                        RETURNING id""")
                .param("source", source).param("repo", repo.id()).param("eco", main).param("sha", sha)
                .param("ref", normalizedRef).param("hash", hash).param("modules", moduleCount)
                .param("packages", packageCount).query(Long.class).single();

        for (var project : projects) {
            String ecosystem = project.project().ecosystem();
            for (var module : project.modules()) {
                long moduleId = jdbc.sql("""
                                INSERT INTO snapshot_module (snapshot_id, project_dir, ecosystem, resolved_commit, coordinates)
                                VALUES (:s, :dir, :eco, :commit, :c) RETURNING id""")
                        .param("s", snapshotId).param("dir", project.project().dir()).param("eco", ecosystem)
                        .param("commit", project.commit()).param("c", module.coordinates()).query(Long.class).single();
                List<Object[]> rows = new ArrayList<>(module.packages().size());
                for (var p : module.packages()) {
                    rows.add(new Object[] {snapshotId, moduleId, ecosystem, p.name(), p.version(),
                            p.scope(), p.type(), p.classifier(), p.optional(), p.direct(), p.depth(),
                            json.writeValueAsString(p.path())});
                }
                jdbcTemplate.batchUpdate("""
                        INSERT INTO snapshot_package (snapshot_id, module_id, ecosystem, name, version, scope, type,
                                                      classifier, optional, direct, depth, path)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)""", rows);
            }
        }
        if (isDefaultBranch) setCurrent(repo.id(), snapshotId);
        return new ImportResult(snapshotId, true, isDefaultBranch, moduleCount, packageCount, false);
    }

    private static String sha(String commitSha) {
        String sha = commitSha == null ? "" : commitSha.trim().toLowerCase();
        if (!COMMIT.matcher(sha).matches()) {
            throw new InvalidInventoryException("commitSha must be a full 40 or 64 character hex commit id");
        }
        return sha;
    }

    private void setCurrent(long repoId, long snapshotId) {
        int changed = jdbc.sql("""
                        UPDATE repository SET current_snapshot_id = :s
                        WHERE id = :r AND current_snapshot_id IS DISTINCT FROM :s""")
                .param("s", snapshotId).param("r", repoId).update();
        // The default branch's dependencies changed: continuous triggers covering this repository check soon.
        if (changed > 0) triggers.ifAvailable(t -> t.repositoryChanged(repoId));
    }

    private static String normalizeRef(String ref) {
        if (ref == null || ref.isBlank()) throw new InvalidInventoryException("ref is required");
        String r = ref.trim();
        return r.startsWith("refs/") ? r : "refs/heads/" + r;
    }

    private static String contentHash(List<ProjectModules> projects) {
        List<String> lines = new ArrayList<>();
        for (var project : projects) for (var m : project.modules()) {
            // Nothing is added for a single project in the root, whose hashes stay what they always were.
            String where = project.project().dir().isEmpty() && project.commit() == null && projects.size() == 1 ? ""
                    : project.project().dir() + "|" + project.project().ecosystem() + "|" + project.commit() + "|";
            lines.add("M " + where + m.coordinates());
            for (var p : m.packages()) {
                lines.add(where + String.join("|", m.coordinates(), String.join(">", p.path()), p.scope(), p.type(),
                        p.classifier(), String.valueOf(p.optional())));
            }
        }
        lines.sort(String::compareTo);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (String line : lines) {
                md.update(line.getBytes(StandardCharsets.UTF_8));
                md.update((byte) '\n');
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
