package dev.patchproof.github;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.inventory.InventoryRefreshJobHandler;
import dev.patchproof.jobs.JobQueue;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Receives GitHub App webhooks. Every delivery must carry a valid HMAC signature; each delivery id is accepted
 * once. Handling only records the delivery and queues durable jobs, so GitHub gets a fast answer and nothing is
 * lost if PatchProof restarts. Installation and repository changes trigger a sync (the sync is authoritative, the
 * payload is only a hint); default-branch pushes trigger an inventory refresh of that exact commit.
 */
@RestController
public class WebhookController {

    private static final Logger log = LoggerFactory.getLogger(WebhookController.class);
    private static final String ZERO_SHA = "0000000000000000000000000000000000000000";

    private final GitHubAppCredentials credentials;
    private final JdbcClient jdbc;
    private final JobQueue jobs;
    private final InstallationSync sync;
    private final ObjectMapper json;

    public WebhookController(GitHubAppCredentials credentials, JdbcClient jdbc, JobQueue jobs, InstallationSync sync,
                             ObjectMapper json) {
        this.credentials = credentials;
        this.jdbc = jdbc;
        this.jobs = jobs;
        this.sync = sync;
        this.json = json;
    }

    @PostMapping("/api/github/webhook")
    @Transactional
    public ResponseEntity<Map<String, Object>> receive(
            @RequestHeader(value = "X-GitHub-Event", required = false) String event,
            @RequestHeader(value = "X-GitHub-Delivery", required = false) String delivery,
            @RequestHeader(value = "X-Hub-Signature-256", required = false) String signature,
            @RequestBody(required = false) byte[] body) {
        PatchProofProperties.App app = credentials.app();
        if (app.webhookSecret() == null || app.webhookSecret().isBlank()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", "webhooks are not configured"));
        }
        byte[] raw = body == null ? new byte[0] : body;
        if (!WebhookSignature.valid(app.webhookSecret(), raw, signature)) {
            log.warn("Rejected webhook delivery {} ({}): bad or missing signature", delivery, event);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "invalid signature"));
        }
        if (event == null || delivery == null || delivery.length() > 100) {
            return ResponseEntity.badRequest().body(Map.of("error", "missing event or delivery id"));
        }

        JsonNode payload = json.readTree(raw);
        String action = payload.path("action").asString(null);
        Long installationId = payload.path("installation").hasNonNull("id") ? payload.path("installation").get("id").asLong() : null;
        String repository = payload.path("repository").path("full_name").asString(null);

        int inserted = jdbc.sql("""
                        INSERT INTO github_webhook_delivery (delivery_id, event, action, installation_id, repository, status)
                        VALUES (:id, :event, :action, :inst, :repo, 'RECEIVED') ON CONFLICT (delivery_id) DO NOTHING""")
                .param("id", delivery).param("event", event).param("action", action).param("inst", installationId)
                .param("repo", repository).update();
        if (inserted == 0) {
            return ResponseEntity.ok(Map.of("duplicate", true));
        }

        String note = route(event, action, installationId, payload);
        jdbc.sql("UPDATE github_webhook_delivery SET status = :s, note = :note WHERE delivery_id = :id")
                .param("s", note == null ? "IGNORED" : "QUEUED").param("note", note).param("id", delivery).update();
        return ResponseEntity.accepted().body(Map.of("accepted", true));
    }

    /** Returns what was queued, or null when the event needs nothing. */
    private String route(String event, String action, Long installationId, JsonNode payload) {
        switch (event) {
            case "installation" -> {
                if (installationId == null) return null;
                if ("deleted".equals(action)) {
                    sync.markDeleted(installationId);
                    return "installation removed";
                }
                sync.request(installationId);
                return "sync installation " + installationId;
            }
            case "installation_repositories", "repository", "installation_target" -> {
                if (installationId == null) return null;
                sync.request(installationId);
                return "sync installation " + installationId;
            }
            case "push" -> {
                return push(payload);
            }
            default -> {
                return null;   // ping and anything we do not act on
            }
        }
    }

    private String push(JsonNode payload) {
        JsonNode repo = payload.path("repository");
        String ref = payload.path("ref").asString("");
        String after = payload.path("after").asString("");
        if (!repo.hasNonNull("id") || payload.path("deleted").asBoolean(false) || after.equals(ZERO_SHA)) return null;
        String defaultBranch = repo.path("default_branch").asString(repo.path("master_branch").asString(""));
        if (!ref.equals("refs/heads/" + defaultBranch)) return null;   // only the default branch is inventoried
        var known = jdbc.sql("""
                        SELECT id FROM repository WHERE github_repo_id = :gid AND enabled AND removed_at IS NULL""")
                .param("gid", repo.get("id").asLong()).query(Long.class).optional();
        if (known.isEmpty() || !credentials.app().refreshInventory()) return null;
        jdbc.sql("UPDATE repository SET default_branch = :b WHERE id = :id").param("b", defaultBranch)
                .param("id", known.get()).update();
        InventoryRefreshJobHandler.request(jobs, jdbc, known.get(), after);
        return "inventory refresh at " + after.substring(0, Math.min(12, after.length()));
    }
}
