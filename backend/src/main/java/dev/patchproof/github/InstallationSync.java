package dev.patchproof.github;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.inventory.InventoryRefreshJobHandler;
import dev.patchproof.jobs.JobHandler;
import dev.patchproof.jobs.JobQueue;
import dev.patchproof.repository.RepositoryService;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * Makes PatchProof's repository list match what each installation has selected on GitHub, and queues an
 * inventory refresh when a default branch moved. Runs on start-up, on a timer and after relevant webhooks, so
 * events missed while PatchProof was down or unreachable are reconciled on the next pass.
 */
@Component
public class InstallationSync implements JobHandler {

    public static final String JOB_TYPE = "GITHUB_SYNC";

    private static final Logger log = LoggerFactory.getLogger(InstallationSync.class);

    private final GitHubAppAuth auth;
    private final GitHubAppApi api;
    private final RepositoryService repositories;
    private final JdbcClient jdbc;
    private final JobQueue jobs;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final PatchProofProperties.App app;

    public InstallationSync(GitHubAppAuth auth, GitHubAppApi api, RepositoryService repositories, JdbcClient jdbc,
                            JobQueue jobs, ObjectMapper json, TransactionTemplate tx, PatchProofProperties props) {
        this.auth = auth;
        this.api = api;
        this.repositories = repositories;
        this.jdbc = jdbc;
        this.jobs = jobs;
        this.json = json;
        this.tx = tx;
        this.app = props.github().app();
    }

    @Override
    public String type() {
        return JOB_TYPE;
    }

    /** Queues a sync of one installation (GitHub's id) or, with null, of all of them. */
    public void request(Long installationId) {
        if (!auth.configured()) return;
        String key = installationId == null ? "all" : String.valueOf(installationId);
        jobs.enqueue(JOB_TYPE, installationId == null ? "{}" : "{\"installationId\":" + installationId + "}",
                "github-sync:" + key, 5);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onStart() {
        request(null);
    }

    @Scheduled(fixedDelayString = "${patchproof.github.app.sync-interval:15m}",
            initialDelayString = "${patchproof.github.app.sync-interval:15m}")
    public void periodic() {
        request(null);
    }

    @Override
    public void handle(JobQueue.Job job, Runnable heartbeat) {
        var payload = json.readTree(job.payload());
        if (payload.hasNonNull("installationId")) {
            long id = payload.get("installationId").asLong();
            Optional<GitHubAppApi.Installation> inst = api.installation(id);
            if (inst.isPresent()) sync(inst.get(), heartbeat);
            else markDeleted(id);
            return;
        }
        List<GitHubAppApi.Installation> all = api.installations();
        Set<Long> seen = new HashSet<>();
        for (var inst : all) {
            seen.add(inst.id());
            sync(inst, heartbeat);
        }
        for (long known : jdbc.sql("SELECT github_installation_id FROM github_installation WHERE deleted_at IS NULL")
                .query(Long.class).list()) {
            if (!seen.contains(known)) markDeleted(known);
        }
    }

    void sync(GitHubAppApi.Installation inst, Runnable heartbeat) {
        long rowId = tx.execute(s -> jdbc.sql("""
                        INSERT INTO github_installation (github_installation_id, account_login, account_id, account_type,
                                                         repository_selection, suspended_at, updated_at)
                        VALUES (:gid, :login, :aid, :type, :sel, CASE WHEN :suspended THEN now() END, now())
                        ON CONFLICT (github_installation_id) DO UPDATE SET account_login = EXCLUDED.account_login,
                            account_id = EXCLUDED.account_id, account_type = EXCLUDED.account_type,
                            repository_selection = EXCLUDED.repository_selection,
                            suspended_at = CASE WHEN :suspended THEN COALESCE(github_installation.suspended_at, now()) END,
                            deleted_at = NULL, updated_at = now()
                        RETURNING id""")
                .param("gid", inst.id()).param("login", inst.accountLogin()).param("aid", inst.accountId())
                .param("type", inst.accountType()).param("sel", inst.repositorySelection())
                .param("suspended", inst.suspended()).query(Long.class).single());
        if (inst.suspended()) {
            // Tokens cannot be issued for a suspended installation; keep everything, act on nothing.
            log.info("Installation {} ({}) is suspended", inst.id(), inst.accountLogin());
            return;
        }

        var selected = api.repositories(inst.id());
        Set<Long> keep = new HashSet<>();
        for (var r : selected) {
            if (r.archived()) continue;   // read-only on GitHub: nothing to remediate
            var upserted = repositories.upsertFromGitHub(rowId, r.id(), r.fullName(), r.defaultBranch(), r.cloneUrl(), r.isPrivate());
            keep.add(upserted.id());
            if (app.refreshInventory()) maybeRefresh(inst.id(), upserted.id(), r.fullName(), r.defaultBranch());
            heartbeat.run();
        }
        tx.executeWithoutResult(s -> {
            List<Long> gone = jdbc.sql("SELECT id FROM repository WHERE installation_id = :inst AND removed_at IS NULL")
                    .param("inst", rowId).query(Long.class).list().stream().filter(id -> !keep.contains(id)).toList();
            if (!gone.isEmpty()) {
                jdbc.sql("UPDATE repository SET removed_at = now(), enabled = FALSE WHERE id IN (:ids)")
                        .param("ids", gone).update();
                log.info("Installation {}: {} repositories no longer selected", inst.id(), gone.size());
            }
            jdbc.sql("UPDATE github_installation SET synced_at = now() WHERE id = :id").param("id", rowId).update();
        });
    }

    /** Queues a refresh when the default branch points at a commit we have neither imported nor attempted. */
    private void maybeRefresh(long installationId, long repoId, String fullName, String branch) {
        Optional<String> head = api.branchHead(installationId, fullName, branch);
        if (head.isEmpty()) return;   // empty repository
        var state = jdbc.sql("""
                        SELECT d.commit_sha, r.inventory_commit FROM repository r
                        LEFT JOIN dependency_snapshot d ON d.id = r.current_snapshot_id WHERE r.id = :id""")
                .param("id", repoId).query((rs, n) -> new String[] {rs.getString(1), rs.getString(2)}).single();
        if (head.get().equals(state[1])) return;
        // Already imported. Without an inventory commit it is read again, once (see V9 and V10).
        if (head.get().equals(state[0]) && state[1] != null) return;
        InventoryRefreshJobHandler.request(jobs, jdbc, repoId, head.get());
    }

    /**
     * Takes the inventory of an app repository again at its current default-branch head, even when that commit was
     * already checked. Returns false for repositories that are not connected through the app.
     */
    public boolean refreshNow(long repoId) {
        if (!auth.configured()) return false;
        var row = jdbc.sql("""
                        SELECT i.github_installation_id, r.full_name, r.default_branch FROM repository r
                        JOIN github_installation i ON i.id = r.installation_id
                        WHERE r.id = :id AND r.removed_at IS NULL AND i.deleted_at IS NULL""")
                .param("id", repoId).query((rs, n) -> new Object[] {rs.getLong(1), rs.getString(2), rs.getString(3)})
                .optional();
        if (row.isEmpty()) return false;
        Optional<String> head = api.branchHead((Long) row.get()[0], (String) row.get()[1], (String) row.get()[2]);
        if (head.isEmpty()) return false;
        InventoryRefreshJobHandler.request(jobs, jdbc, repoId, head.get(), true);
        return true;
    }

    public void markDeleted(long installationId) {
        tx.executeWithoutResult(s -> {
            int n = jdbc.sql("""
                            UPDATE github_installation SET deleted_at = COALESCE(deleted_at, now()), updated_at = now()
                            WHERE github_installation_id = :gid""").param("gid", installationId).update();
            if (n > 0) {
                jdbc.sql("""
                                UPDATE repository SET removed_at = COALESCE(removed_at, now()), enabled = FALSE
                                WHERE installation_id = (SELECT id FROM github_installation WHERE github_installation_id = :gid)""")
                        .param("gid", installationId).update();
            }
        });
        auth.forget(installationId);
        log.info("Installation {} was removed; its repositories are disabled and their history kept", installationId);
    }
}
