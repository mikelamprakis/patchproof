package dev.patchproof.repository;

import dev.patchproof.config.PatchProofProperties;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Registered repositories and the per-repository token CI uses to upload dependency inventories. */
@Service
public class RepositoryService {

    private static final Pattern FULL_NAME = Pattern.compile("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+");
    private static final SecureRandom RANDOM = new SecureRandom();

    public record Repo(long id, String fullName, String defaultBranch, boolean enabled, Long currentSnapshotId) {}

    public record Registered(Repo repository, String ingestToken) {}

    private static final Pattern BUILD_COMMAND = Pattern.compile("[A-Za-z0-9_./:=@+, -]{1,300}");

    private final JdbcClient jdbc;
    private final PatchProofProperties properties;

    public RepositoryService(JdbcClient jdbc, PatchProofProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    @Transactional
    public Registered register(String fullName, String defaultBranch) {
        return register(fullName, defaultBranch, null, null);
    }

    @Transactional
    public Registered register(String fullName, String defaultBranch, String cloneUrl, String buildCommand) {
        if (fullName == null || !FULL_NAME.matcher(fullName).matches()) {
            throw new IllegalArgumentException("fullName must look like owner/name");
        }
        String branch = defaultBranch == null || defaultBranch.isBlank() ? "main" : defaultBranch.trim();
        String token = newToken();
        try {
            long id = jdbc.sql("""
                            INSERT INTO repository (full_name, default_branch, ingest_token_hash, clone_url, build_command)
                            VALUES (:name, :branch, :hash, :clone, :build) RETURNING id""")
                    .param("name", fullName).param("branch", branch).param("hash", sha256(token))
                    .param("clone", validCloneUrl(cloneUrl)).param("build", validBuildCommand(buildCommand))
                    .query(Long.class).single();
            return new Registered(find(id).orElseThrow(), token);
        } catch (DuplicateKeyException e) {
            throw new IllegalArgumentException("repository " + fullName + " is already registered");
        }
    }

    /** Updates how PatchProof clones and builds the repository. Blank values fall back to the defaults. */
    @Transactional
    /** aiRepair: null keeps the current setting. */
    public void updateSettings(long id, String cloneUrl, String buildCommand, String projectDir, Boolean aiRepair) {
        int updated = jdbc.sql("""
                        UPDATE repository SET clone_url = :clone, build_command = :build, project_dir = :dir,
                               ai_repair = COALESCE(:ai, ai_repair)
                        WHERE id = :id""")
                .param("ai", aiRepair)
                .param("clone", validCloneUrl(cloneUrl)).param("build", validBuildCommand(buildCommand))
                .param("dir", dev.patchproof.inventory.MavenProjectLocator.validDir(projectDir))
                .param("id", id).update();
        if (updated == 0) throw new IllegalArgumentException("unknown repository " + id);
    }

    /**
     * Clone URLs are https (credentials are added per command, never stored) or, for the local demo only, a
     * file URL to a bare repository.
     */
    public String validCloneUrl(String url) {
        if (url == null || url.isBlank()) return null;
        String u = url.trim();
        if (u.matches("https://[A-Za-z0-9.-]+(:\\d+)?/[A-Za-z0-9_./-]+") && !u.contains("..")) return u;
        if (properties.github().allowFileCloneUrls() && u.matches("file:///[A-Za-z0-9_./ -]+") && !u.contains("..")) {
            return u;
        }
        throw new IllegalArgumentException(properties.github().allowFileCloneUrls()
                ? "cloneUrl must be an https:// or file:/// URL" : "cloneUrl must be an https:// URL without credentials");
    }

    static String validBuildCommand(String command) {
        if (command == null || command.isBlank()) return null;
        String c = command.trim();
        if (!BUILD_COMMAND.matcher(c).matches()) {
            throw new IllegalArgumentException("buildCommand may contain letters, digits, spaces and ._/:=@+,- only");
        }
        return c;
    }

    /**
     * Creates or updates a repository selected in a GitHub App installation. Matches on GitHub's repository id
     * (survives renames and transfers), then on name, so a repository registered by hand is adopted. Returns the
     * id and whether it was new or re-added.
     */
    @Transactional
    public Upserted upsertFromGitHub(long installationRowId, long githubRepoId, String fullName, String defaultBranch,
                                     String cloneUrl, boolean isPrivate) {
        if (fullName == null || !FULL_NAME.matcher(fullName).matches()) {
            throw new IllegalArgumentException("unexpected repository name from GitHub: " + fullName);
        }
        String clone = validCloneUrl(cloneUrl);
        var existing = jdbc.sql("""
                        SELECT id, removed_at IS NOT NULL AS removed FROM repository
                        WHERE github_repo_id = :gid OR (github_repo_id IS NULL AND full_name = :name)
                        ORDER BY (github_repo_id = :gid) DESC NULLS LAST LIMIT 1""")
                .param("gid", githubRepoId).param("name", fullName)
                .query((rs, n) -> new long[] {rs.getLong(1), rs.getBoolean(2) ? 1 : 0}).optional();
        if (existing.isPresent()) {
            long id = existing.get()[0];
            // A different, older row may still hold the new name after a rename/transfer swap: free it.
            jdbc.sql("UPDATE repository SET full_name = full_name || '~' || id WHERE full_name = :name AND id <> :id")
                    .param("name", fullName).param("id", id).update();
            jdbc.sql("""
                            UPDATE repository SET github_repo_id = :gid, full_name = :name, default_branch = :branch,
                                   clone_url = :clone, private = :private, installation_id = :inst, source = 'GITHUB_APP',
                                   enabled = CASE WHEN removed_at IS NOT NULL THEN TRUE ELSE enabled END, removed_at = NULL
                            WHERE id = :id""")
                    .param("gid", githubRepoId).param("name", fullName).param("branch", defaultBranch)
                    .param("clone", clone).param("private", isPrivate).param("inst", installationRowId).param("id", id)
                    .update();
            return new Upserted(id, existing.get()[1] == 1);
        }
        long id = jdbc.sql("""
                        INSERT INTO repository (full_name, default_branch, ingest_token_hash, clone_url, github_repo_id,
                                                source, private, installation_id)
                        VALUES (:name, :branch, :hash, :clone, :gid, 'GITHUB_APP', :private, :inst) RETURNING id""")
                .param("name", fullName).param("branch", defaultBranch).param("hash", sha256(newToken()))
                .param("clone", clone).param("gid", githubRepoId).param("private", isPrivate)
                .param("inst", installationRowId).query(Long.class).single();
        return new Upserted(id, true);
    }

    public record Upserted(long id, boolean added) {}

    @Transactional
    public String rotateToken(long id) {
        String token = newToken();
        int updated = jdbc.sql("UPDATE repository SET ingest_token_hash = :hash WHERE id = :id")
                .param("hash", sha256(token)).param("id", id).update();
        if (updated == 0) throw new IllegalArgumentException("unknown repository " + id);
        return token;
    }

    public Optional<Repo> find(long id) {
        return jdbc.sql("SELECT id, full_name, default_branch, enabled, current_snapshot_id FROM repository WHERE id = :id")
                .param("id", id).query(RepositoryService::map).optional();
    }

    /** Resolves a repository from its name and CI token, comparing the token hash in constant time. */
    public Optional<Repo> authenticate(String fullName, String token) {
        if (fullName == null || token == null || token.isBlank()) return Optional.empty();
        var row = jdbc.sql("""
                        SELECT id, full_name, default_branch, enabled, current_snapshot_id, ingest_token_hash
                        FROM repository WHERE full_name = :name""")
                .param("name", fullName)
                .query((rs, n) -> new Object[] {map(rs, n), rs.getString("ingest_token_hash")}).optional();
        if (row.isEmpty()) return Optional.empty();
        byte[] expected = ((String) row.get()[1]).getBytes(StandardCharsets.US_ASCII);
        byte[] actual = sha256(token).getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(expected, actual) ? Optional.of((Repo) row.get()[0]) : Optional.empty();
    }

    private static Repo map(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        long snap = rs.getLong("current_snapshot_id");
        return new Repo(rs.getLong("id"), rs.getString("full_name"), rs.getString("default_branch"),
                rs.getBoolean("enabled"), rs.wasNull() ? null : snap);
    }

    private static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return "ppi_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
