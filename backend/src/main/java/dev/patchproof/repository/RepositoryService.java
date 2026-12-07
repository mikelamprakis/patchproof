package dev.patchproof.repository;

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

    private final JdbcClient jdbc;

    public RepositoryService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public Registered register(String fullName, String defaultBranch) {
        if (fullName == null || !FULL_NAME.matcher(fullName).matches()) {
            throw new IllegalArgumentException("fullName must look like owner/name");
        }
        String branch = defaultBranch == null || defaultBranch.isBlank() ? "main" : defaultBranch.trim();
        String token = newToken();
        try {
            long id = jdbc.sql("""
                            INSERT INTO repository (full_name, default_branch, ingest_token_hash)
                            VALUES (:name, :branch, :hash) RETURNING id""")
                    .param("name", fullName).param("branch", branch).param("hash", sha256(token))
                    .query(Long.class).single();
            return new Registered(find(id).orElseThrow(), token);
        } catch (DuplicateKeyException e) {
            throw new IllegalArgumentException("repository " + fullName + " is already registered");
        }
    }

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
