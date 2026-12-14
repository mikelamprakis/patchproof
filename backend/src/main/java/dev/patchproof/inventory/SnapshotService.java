package dev.patchproof.inventory;

import dev.patchproof.repository.RepositoryService.Repo;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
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

    public record ImportResult(long snapshotId, boolean created, boolean current, int modules, int packages) {}

    private final MavenTreeParser parser;
    private final JdbcClient jdbc;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper json;
    private final ObjectProvider<TriggerService> triggers;

    public SnapshotService(MavenTreeParser parser, JdbcClient jdbc, JdbcTemplate jdbcTemplate, ObjectMapper json,
                           ObjectProvider<TriggerService> triggers) {
        this.parser = parser;
        this.jdbc = jdbc;
        this.jdbcTemplate = jdbcTemplate;
        this.json = json;
        this.triggers = triggers;
    }

    /**
     * Imports a Maven multi-module tree. Uploading the same tree for the same commit again is idempotent.
     * Uploads for the repository's default branch become its current inventory.
     */
    @Transactional
    public ImportResult importMaven(Repo repo, String commitSha, String ref, List<JsonNode> moduleTrees) {
        return importMaven(repo, commitSha, ref, moduleTrees, "CI_UPLOAD");
    }

    /** @param source CI_UPLOAD (pushed by the repository's CI) or PATCHPROOF (resolved by PatchProof itself) */
    @Transactional
    public ImportResult importMaven(Repo repo, String commitSha, String ref, List<JsonNode> moduleTrees, String source) {
        String sha = commitSha == null ? "" : commitSha.trim().toLowerCase();
        if (!COMMIT.matcher(sha).matches()) {
            throw new InvalidInventoryException("commitSha must be a full 40 or 64 character hex commit id");
        }
        String normalizedRef = normalizeRef(ref);
        List<MavenTreeParser.ParsedModule> modules = parser.parse(moduleTrees);
        String hash = contentHash(modules);
        boolean isDefaultBranch = normalizedRef.equals("refs/heads/" + repo.defaultBranch());

        var existing = jdbc.sql("""
                        SELECT id FROM dependency_snapshot
                        WHERE repository_id = :repo AND commit_sha = :sha AND content_hash = :hash""")
                .param("repo", repo.id()).param("sha", sha).param("hash", hash).query(Long.class).optional();
        int packageCount = modules.stream().mapToInt(m -> m.packages().size()).sum();
        if (existing.isPresent()) {
            if (isDefaultBranch) setCurrent(repo.id(), existing.get());
            return new ImportResult(existing.get(), false, isDefaultBranch, modules.size(), packageCount);
        }

        long snapshotId = jdbc.sql("""
                        INSERT INTO dependency_snapshot
                            (repository_id, ecosystem, commit_sha, ref, source, content_hash, module_count, package_count)
                        VALUES (:repo, :eco, :sha, :ref, :source, :hash, :modules, :packages)
                        RETURNING id""")
                .param("source", source).param("repo", repo.id()).param("eco", MavenTreeParser.ECOSYSTEM).param("sha", sha)
                .param("ref", normalizedRef).param("hash", hash).param("modules", modules.size())
                .param("packages", packageCount).query(Long.class).single();

        for (var module : modules) {
            long moduleId = jdbc.sql("""
                            INSERT INTO snapshot_module (snapshot_id, coordinates) VALUES (:s, :c) RETURNING id""")
                    .param("s", snapshotId).param("c", module.coordinates()).query(Long.class).single();
            List<Object[]> rows = new ArrayList<>(module.packages().size());
            for (var p : module.packages()) {
                rows.add(new Object[] {snapshotId, moduleId, MavenTreeParser.ECOSYSTEM, p.name(), p.version(),
                        p.scope(), p.type(), p.classifier(), p.optional(), p.direct(), p.depth(),
                        json.writeValueAsString(p.path())});
            }
            jdbcTemplate.batchUpdate("""
                    INSERT INTO snapshot_package (snapshot_id, module_id, ecosystem, name, version, scope, type,
                                                  classifier, optional, direct, depth, path)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)""", rows);
        }
        if (isDefaultBranch) setCurrent(repo.id(), snapshotId);
        return new ImportResult(snapshotId, true, isDefaultBranch, modules.size(), packageCount);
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

    private static String contentHash(List<MavenTreeParser.ParsedModule> modules) {
        List<String> lines = new ArrayList<>();
        for (var m : modules) {
            lines.add("M " + m.coordinates());
            for (var p : m.packages()) {
                lines.add(String.join("|", m.coordinates(), String.join(">", p.path()), p.scope(), p.type(),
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
