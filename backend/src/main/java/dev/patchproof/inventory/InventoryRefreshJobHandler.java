package dev.patchproof.inventory;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.ecosystem.EcosystemAdapter;
import dev.patchproof.ecosystem.Ecosystems;
import dev.patchproof.ecosystem.Ecosystems.Found;
import dev.patchproof.inventory.SnapshotService.ProjectModules;
import dev.patchproof.repository.Projects;
import dev.patchproof.repository.Projects.Key;
import dev.patchproof.exec.CommandRunner;
import dev.patchproof.jobs.JobHandler;
import dev.patchproof.jobs.JobQueue;
import dev.patchproof.repository.RepositoryService;
import dev.patchproof.scm.GitHubTokenProvider;
import dev.patchproof.scm.GitWorkspace;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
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
    private final Projects projects;
    private final CommandRunner commands;
    private final GitHubTokenProvider tokens;
    private final PatchProofProperties props;

    public InventoryRefreshJobHandler(JdbcClient jdbc, ObjectMapper json, RepositoryService repositories,
                                      SnapshotService snapshots, Ecosystems ecosystems, CommandRunner commands,
                                      GitHubTokenProvider tokens, PatchProofProperties props, Projects projects) {
        this.projects = projects;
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
            // The operator's folder wins; otherwise find every project (root, backend/, frontend/, ...).
            String override = row[2];
            List<Found> found;
            String missing;
            if (override != null) {
                Path folder = ProjectLocator.resolve(workingCopy, override);
                found = ecosystems.at(folder).stream().map(a -> new Found(override, a)).toList();
                missing = !found.isEmpty() ? null : ecosystems.missing(folder) != null ? ecosystems.missing(folder)
                        : "No supported project in the configured folder " + (override.isEmpty() ? "(repository root)" : override + "/")
                        + ". Supported: " + ecosystems.supported() + ".";
            } else {
                var detection = ecosystems.detect(workingCopy);
                found = detection.projects();
                missing = detection.note();
                jdbc.sql("UPDATE repository SET detected_project_dir = :d WHERE id = :id")
                        .param("d", found.isEmpty() ? null : found.getFirst().dir()).param("id", repoId).update();
            }
            if (found.isEmpty()) {
                status(repoId, "UNSUPPORTED", missing);
                return;
            }
            projects.found(repoId, found.stream().map(f -> new Key(f.dir(), f.adapter().ecosystem())).toList());
            resolve(repo, commit, workingCopy, logFile, missing, heartbeat);
        } catch (IOException | RuntimeException e) {
            status(repoId, "FAILED", "Could not take the inventory: " + e.getMessage());
            throw e;
        } finally {
            deleteRecursively(workingCopy);
        }
    }

    /** Reads each covered project. One that cannot be read keeps its last known dependencies and does not stop the others. */
    private void resolve(RepositoryService.Repo repo, String commit, Path workingCopy, Path logFile, String missing, Runnable heartbeat) {
        List<ProjectModules> modules = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        boolean anyRead = false;
        for (var project : projects.covered(repo.id())) {
            Key key = new Key(project.dir(), project.ecosystem());
            String where = project.dir().isEmpty() ? "" : " in " + project.dir() + "/";
            EcosystemAdapter.Inventory resolved;
            try {
                resolved = ecosystems.of(project.ecosystem()).inventory(ProjectLocator.resolve(workingCopy, project.dir()), logFile);
            } catch (IOException | RuntimeException e) {
                log.warn("Inventory of {}{} at {} failed", repo.fullName(), where, commit, e);
                resolved = EcosystemAdapter.Inventory.failed("The " + project.ecosystem() + " project could not be read: "
                        + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage().lines().findFirst().orElse("")));
            }
            heartbeat.run();
            if (resolved.ok()) {
                anyRead = true;
                modules.add(new ProjectModules(key, null, resolved.modules()));
                projects.status(repo.id(), key, "OK", resolved.note());
                notes.add(project.ecosystem() + ": " + resolved.modules().size() + " modules, "
                        + resolved.modules().stream().mapToInt(m -> m.packages().size()).sum() + " packages" + where
                        + (resolved.note() == null ? "" : ". " + resolved.note()));
                continue;
            }
            var known = snapshots.current(repo.id(), key, commit);
            known.ifPresent(modules::add);
            if (known.isPresent() && known.get().commit() == null) {   // this commit's dependencies came from a CI upload
                anyRead = true;
                projects.status(repo.id(), key, "OK", null);
                continue;
            }
            String note = resolved.note() + (known.isEmpty() ? "" : " Its dependencies from commit " + known.get().commit().substring(0, 12) + " are kept.");
            projects.status(repo.id(), key, "FAILED", note);
            problems.add((project.dir().isEmpty() ? "" : "In " + project.dir() + "/: ") + note);
        }
        if (!anyRead) {
            // Deterministic for this commit: record it and wait for the next commit instead of retrying.
            status(repo.id(), "FAILED", String.join(" ", problems) + " Commit " + commit.substring(0, 12) + ". See the log.");
            return;
        }
        snapshots.importProjects(repo, commit, "refs/heads/" + repo.defaultBranch(), modules, "PATCHPROOF");
        String note = "Commit " + commit.substring(0, 12) + ". " + String.join("; ", notes);
        if (!problems.isEmpty()) note = String.join(" ", problems) + " " + note;
        status(repo.id(), problems.isEmpty() ? "OK" : "PARTIAL", note + (missing == null ? "" : ". Not covered: " + missing));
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
