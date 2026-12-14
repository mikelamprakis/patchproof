package dev.patchproof.scm;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.github.GitHubAppAuth;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Supplies the credential for one repository. Repositories that come from a GitHub App installation get a
 * one-hour installation token limited to that repository (contents, pull requests, statuses). Repositories
 * registered by hand fall back to the configured token, when there is one.
 */
@Component
public class GitHubTokenProvider {

    private final String token;
    private final GitHubAppAuth app;
    private final JdbcClient jdbc;

    public GitHubTokenProvider(PatchProofProperties properties, GitHubAppAuth app, JdbcClient jdbc) {
        this.token = properties.github().token();
        this.app = app;
        this.jdbc = jdbc;
    }

    public String tokenFor(String fullName) {
        if (app.configured()) {
            var installation = jdbc.sql("""
                            SELECT i.github_installation_id FROM repository r
                            JOIN github_installation i ON i.id = r.installation_id
                            WHERE r.full_name = :name AND i.deleted_at IS NULL AND r.removed_at IS NULL""")
                    .param("name", fullName).query(Long.class).optional();
            if (installation.isPresent()) {
                return app.repositoryToken(installation.get(), fullName.substring(fullName.indexOf('/') + 1));
            }
        }
        if (token == null || token.isBlank()) {
            throw new IllegalStateException("no GitHub credential for " + fullName + ": install the PatchProof GitHub "
                    + "App on it or configure patchproof.github.token");
        }
        return token;
    }
}
