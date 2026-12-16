package dev.patchproof.inventory;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.ecosystem.EcosystemAdapter;
import dev.patchproof.ecosystem.Ecosystems;
import dev.patchproof.exec.CommandRunner;
import dev.patchproof.jobs.JobHandler;
import dev.patchproof.jobs.JobQueue;
import dev.patchproof.repository.RepositoryService;
import dev.patchproof.scm.GitHubTokenProvider;
import dev.patchproof.scm.GitWorkspace;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Takes a dependency inventory without CI: clones the repository at an exact default-branch commit, resolves its
 * dependencies and imports them as the current snapshot. Repositories without a supported project are marked
 * UNSUPPORTED rather than failing. A repository with CI uploads can use both: snapshots are idempotent
 * per commit.
 */
@Component
public class InventoryRefreshJobHandler implements JobHandler {

    public static final String JOB_TYPE = "INVENTORY_REFRESH";

    private static final Logger log = LoggerFactory.getLogger(InventoryRefreshJobHandler.class);

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final RepositoryService repositories;
    private final SnapshotService snapshots;
    private final Ecosystems ecosystems;
    private final CommandRunner commands;
    private final GitHubTokenProvider tokens;
    private final PatchProofProperties props;

    public InventoryRefreshJobHandler(JdbcClient jdbc, ObjectMapper json, RepositoryService repositories,
                                      SnapshotService snapshots, Ecosystems ecosystems, CommandRunner commands,
                                      GitHubTokenProvider tokens, PatchProofProperties props) {
        this.jdbc = jdbc;
        this.json = json;
        this.repositories = repositories;
        this.snapshots = snapshots;
        this.ecosystems = ecosystems;
        this.commands = commands;
        this.tokens = tokens;
        this.props = props;
    }

    /** Queues a refresh of one repository at one commit (deduplicated per commit). */
    public static void request(JobQueue jobs, JdbcClient jdbc, long repositoryId, String commit) {
        request(jobs, jdbc, repositoryId, commit, false);
    }

    /** force: take it again even if this commit was already inventoried (e.g. after the project folder changed). */
    public static void request(JobQueue jobs, JdbcClient jdbc, long repositoryId, String commit, boolean force) {
        if (!commit.matches("[0-9a-f]{40}|[0-9a-f]{64}")) return;
        jdbc.sql("""
                        UPDATE repository SET inventory_status = 'QUEUED', inventory_commit = :sha, inventory_note = NULL
                        WHERE id = :id AND (:force OR inventory_commit IS DISTINCT FROM :sha OR inventory_status IS NULL)""")
                .param("sha", commit).param("id", repositoryId).param("force", force).update();
        jobs.enqueue(JOB_TYPE, "{\"repositoryId\":" + repositoryId + ",\"commit\":\"" + commit + "\"}",
                "inventory:" + repositoryId + ":" + commit, 3);
    }

    @Override
    public String type() {
        return JOB_TYPE;
    }

    @Override
    public void handle(JobQueue.Job job, Runnable heartbeat) throws Exception {
        var payload = json.readTree(job.payload());
        long repoId = payload.get("repositoryId").asLong();
        String commit = payload.get("commit").asString();
        var repo = repositories.find(repoId).orElse(null);
        if (repo == null || !repo.enabled()) return;
        var row = jdbc.sql("SELECT clone_url, inventory_commit, project_dir FROM repository WHERE id = :id").param("id", repoId)
                .query((rs, n) -> new String[] {rs.getString(1), rs.getString(2), rs.getString(3)}).single();
        if (row[1] != null && !row[1].equals(commit)) {
            log.info("Skipping inventory of {} at {}: a newer commit {} is queued", repo.fullName(), commit, row[1]);
            return;
        }
        String cloneUrl = row[0] != null ? row[0] : props.github().webUrl() + "/" + repo.fullName() + ".git";

        Path dir = Path.of(props.workDir()).toAbsolutePath().normalize().resolve("inventory").resolve(String.valueOf(repoId));
        Path workingCopy = dir.resolve("repo");
        Path logFile = dir.resolve("inventory.log");
        Files.createDirectories(dir);
        Files.deleteIfExists(logFile);
        status(repoId, "RESOLVING", null);
        try {
            deleteRecursively(workingCopy);
            String token = cloneUrl.startsWith("https://") ? tokens.tokenFor(repo.fullName()) : null;
            new GitWorkspace(commands, workingCopy, logFile, token).cloneAt(cloneUrl, commit, "patchproof-inventory");
            heartbeat.run();
            // The operator's folder wins; otherwise find the project (root, or e.g. backend/ in a monorepo).
            String override = row[2];
            String projectDir;
            EcosystemAdapter ecosystem;
            String also = "";
            if (override != null) {
                projectDir = override;
                Path dirPath = ProjectLocator.resolve(workingCopy, projectDir);
                ecosystem = ecosystems.at(dirPath).orElse(null);
                if (ecosystem == null) {
                    String missing = ecosystems.missing(dirPath);
                    status(repoId, "UNSUPPORTED", missing != null ? missing : "No supported project in the configured folder "
                            + (projectDir.isEmpty() ? "(repository root)" : projectDir + "/") + ". Supported: " + ecosystems.supported() + ".");
                    return;
                }
            } else {
                var found = ecosystems.detect(workingCopy);
                jdbc.sql("UPDATE repository SET detected_project_dir = :d WHERE id = :id").param("d", found.dir())
                        .param("id", repoId).update();
                if (found.adapter() == null) {
                    status(repoId, "UNSUPPORTED", found.note());
                    return;
                }
                ecosystem = found.adapter();
                projectDir = found.dir();
                if (!found.others().isEmpty()) {
                    also = "; not covered: other projects in " + String.join(", ", found.others()) + " (set the project folder to choose)";
                }
            }
            Path project = ProjectLocator.resolve(workingCopy, projectDir);
            var resolved = ecosystem.inventory(project, logFile);
            if (!resolved.ok()) {
                // Deterministic for this commit: record it and wait for the next commit instead of retrying.
                status(repoId, "FAILED", resolved.note() + " Commit " + commit.substring(0, 12) + ". See the log.");
                return;
            }
            var result = snapshots.importModules(repo, commit, "refs/heads/" + repo.defaultBranch(), ecosystem.ecosystem(),
                    resolved.modules(), "PATCHPROOF");
            status(repoId, "OK", ecosystem.ecosystem() + ": " + result.modules() + " modules, " + result.packages() + " packages at "
                    + commit.substring(0, 12) + (projectDir.isEmpty() ? "" : " in " + projectDir + "/") + also
                    + (resolved.note() == null ? "" : ". " + resolved.note()));
        } catch (IOException | RuntimeException e) {
            status(repoId, "FAILED", "Could not take the inventory: " + e.getMessage());
            throw e;
        } finally {
            deleteRecursively(workingCopy);
        }
    }

    private void status(long repoId, String status, String note) {
        jdbc.sql("""
                        UPDATE repository SET inventory_status = :s, inventory_note = :note, inventory_checked_at = now()
                        WHERE id = :id""")
                .param("s", status).param("note", note).param("id", repoId).update();
    }

    private static void deleteRecursively(Path p) throws IOException {
        if (!Files.exists(p)) return;
        try (Stream<Path> walk = Files.walk(p)) {
            for (Path f : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(f);
        }
    }
}
