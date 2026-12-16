package dev.patchproof.github;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.web.Rows;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/** Connection status for the dashboard's GitHub page, and a manual "sync now". */
@RestController
public class GitHubController {

    private final PatchProofProperties props;
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final dev.patchproof.inventory.ManualInventory manualInventory;
    private final InstallationSync sync;
    private final GitHubAppCredentials credentials;

    public GitHubController(PatchProofProperties props, JdbcClient jdbc, ObjectMapper json, InstallationSync sync,
                            GitHubAppCredentials credentials,
                            dev.patchproof.inventory.ManualInventory manualInventory) {
        this.manualInventory = manualInventory;
        this.props = props;
        this.credentials = credentials;
        this.jdbc = jdbc;
        this.json = json;
        this.sync = sync;
    }

    @GetMapping("/api/github/status")
    public Map<String, Object> status() {
        var app = credentials.app();
        String web = props.github().webUrl();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("appConfigured", app.configured());
        out.put("source", !app.configured() ? null : credentials.fromConfig() ? "config" : "setup");
        out.put("appName", credentials.stored().map(GitHubAppCredentials.Stored::name).orElse(app.slug()));
        out.put("appUrl", credentials.stored().map(GitHubAppCredentials.Stored::htmlUrl).orElse(null));
        out.put("appId", app.id());
        out.put("slug", app.slug());
        out.put("webhooksConfigured", app.webhookSecret() != null && !app.webhookSecret().isBlank());
        out.put("signInConfigured", app.signInConfigured());
        out.put("webUrl", web);
        out.put("webhookUrl", props.publicUrl() + "/api/github/webhook");
        out.put("installUrl", app.slug() == null || app.slug().isBlank() ? null : web + "/apps/" + app.slug() + "/installations/new");
        out.put("syncInterval", app.syncInterval().toString());
        out.put("installations", jdbc.sql("""
                        SELECT i.github_installation_id AS id, i.account_login, i.account_type, i.repository_selection,
                               i.suspended_at, i.deleted_at, i.synced_at, i.created_at,
                               (SELECT count(*) FROM repository r WHERE r.installation_id = i.id AND r.removed_at IS NULL) AS repository_count
                        FROM github_installation i ORDER BY i.deleted_at NULLS FIRST, i.account_login""")
                .query(Rows.mapper(json)).list().stream().peek(i -> i.put("configureUrl",
                        "Organization".equals(i.get("accountType"))
                                ? web + "/organizations/" + i.get("accountLogin") + "/settings/installations/" + i.get("id")
                                : web + "/settings/installations/" + i.get("id"))).toList());
        out.put("deliveries", jdbc.sql("""
                        SELECT delivery_id, event, action, repository, status, note, received_at
                        FROM github_webhook_delivery ORDER BY received_at DESC LIMIT 15""")
                .query(Rows.mapper(json)).list());
        return out;
    }

    /** Takes the inventory of a repository again at its current default-branch head. */
    @PostMapping("/api/repositories/{id}/inventory")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> refreshInventory(@org.springframework.web.bind.annotation.PathVariable long id) {
        if (!sync.refreshNow(id) && !manualInventory.request(id)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "this repository is not connected any more");
        }
        return Map.of("queued", true);
    }

    @PostMapping("/api/github/sync")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> syncNow() {
        if (!credentials.configured()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "the GitHub App is not configured");
        }
        sync.request(null);
        return Map.of("queued", true);
    }
}
