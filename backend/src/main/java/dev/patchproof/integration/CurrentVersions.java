package dev.patchproof.integration;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.exec.BuildRunner;
import dev.patchproof.exec.CommandRunner;
import dev.patchproof.inventory.ProjectLocator;
import dev.patchproof.remediation.BuiltArtifacts;
import dev.patchproof.remediation.RemediationModel.Artifact;
import dev.patchproof.scm.GitHubTokenProvider;
import dev.patchproof.scm.GitWorkspace;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Builds the version of a service that runs today: its repository at one pinned commit, built in the usual build
 * sandbox with tests skipped (its own CI already ran them). Jars are kept per commit, so later tests reuse them.
 */
@Component
public class CurrentVersions {

    private static final int KEEP = 3;

    /** A build's output folder: jars at their repository-relative paths. */
    public record Built(String repository, String commit, Path folder, List<Artifact> artifacts) {}

    public record Repo(long id, String fullName, String cloneUrl, String buildCommand, String projectDir, String commit) {}

    private final JdbcClient jdbc;
    private final CommandRunner commands;
    private final BuildRunner builds;
    private final GitHubTokenProvider tokens;
    private final PatchProofProperties props;

    public CurrentVersions(JdbcClient jdbc, CommandRunner commands, BuildRunner builds, GitHubTokenProvider tokens,
                           PatchProofProperties props) {
        this.jdbc = jdbc;
        this.commands = commands;
        this.builds = builds;
        this.tokens = tokens;
        this.props = props;
    }

    /** commit is the one in the current inventory, or null before the first inventory. */
    public Repo repository(long id) {
        return jdbc.sql("""
                        SELECT r.id, r.full_name, r.clone_url, r.build_command,
                               COALESCE(r.project_dir, r.detected_project_dir, '') AS dir, s.commit_sha
                        FROM repository r LEFT JOIN dependency_snapshot s ON s.id = r.current_snapshot_id
                        WHERE r.id = :id AND r.removed_at IS NULL""")
                .param("id", id)
                .query((rs, n) -> new Repo(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6)))
                .optional().orElseThrow(() -> new IllegalStateException("A repository in this setup is no longer connected."));
    }

    public Built build(Repo repo, String commit, Path log) throws IOException {
        if (commit == null) {
            throw new IllegalStateException("There is no dependency inventory of " + repo.fullName() + " yet, so its current commit is unknown.");
        }
        String command = (repo.buildCommand() == null || repo.buildCommand().isBlank()
                ? props.remediation().defaultBuildCommand() : repo.buildCommand()) + " -DskipTests";
        Path root = root().resolve("builds").resolve(String.valueOf(repo.id()));
        Path folder = root.resolve(commit + "-" + HexFormat.of().toHexDigits((command + "|" + repo.projectDir()).hashCode()));
        Path done = folder.resolve(".complete");
        if (Files.exists(done)) {
            Files.setLastModifiedTime(done, FileTime.from(Instant.now()));
            return new Built(repo.fullName(), commit, folder, jars(folder));
        }
        Path workingCopy = root.resolve("checkout");
        try {
            Path project = checkout(repo, commit, workingCopy, log);
            if (!Files.isRegularFile(project.resolve("pom.xml"))) {
                throw new IllegalStateException("Containers can only start Java services, and " + repo.fullName()
                        + " is not a Maven project. Use the \"Your CI\" option for this setup.");
            }
            var result = builds.run(project, BuildRunner.parse(command), log, props.remediation().buildTimeout());
            if (!result.ok()) {
                throw new IllegalStateException("The current version of " + repo.fullName() + " (" + commit.substring(0, 12)
                        + ") does not build" + (result.timedOut() ? " in time." : "."));
            }
            delete(folder);
            for (Artifact a : BuiltArtifacts.list(workingCopy, project)) {
                Path to = folder.resolve(a.path());
                Files.createDirectories(to.getParent());
                Files.copy(workingCopy.resolve(a.path()), to);
            }
            Files.createDirectories(folder);
            Files.createFile(done);
        } finally {
            delete(workingCopy);
        }
        prune(root);
        return new Built(repo.fullName(), commit, folder, jars(folder));
    }

    /** Clones the repository at the commit and returns its Maven project folder. */
    public Path checkout(Repo repo, String commit, Path workingCopy, Path log) throws IOException {
        delete(workingCopy);
        String url = repo.cloneUrl() != null ? repo.cloneUrl() : props.github().webUrl() + "/" + repo.fullName() + ".git";
        String token = url.startsWith("https://") ? tokens.tokenFor(repo.fullName()) : null;
        new GitWorkspace(commands, workingCopy, log, token).cloneAt(url, commit, "patchproof-integration");
        return ProjectLocator.resolve(workingCopy, repo.projectDir());
    }

    Path root() {
        return Path.of(props.workDir()).toAbsolutePath().normalize().resolve("integration");
    }

    private static List<Artifact> jars(Path folder) throws IOException {
        List<Artifact> out = new ArrayList<>();
        try (Stream<Path> files = Files.walk(folder)) {
            for (Path p : files.filter(Files::isRegularFile).filter(f -> !f.endsWith(".complete")).sorted().toList()) {
                out.add(new Artifact(folder.relativize(p).toString(), BuiltArtifacts.sha256(p), Files.size(p)));
            }
        }
        return out;
    }

    private static void prune(Path root) throws IOException {
        List<Path> complete;
        try (Stream<Path> dirs = Files.list(root)) {
            complete = new ArrayList<>(dirs.map(d -> d.resolve(".complete")).filter(Files::exists).toList());
        }
        complete.sort(Comparator.comparing((Path p) -> p.toFile().lastModified()).reversed());
        for (Path old : complete.stream().skip(KEEP).toList()) delete(old.getParent());
    }

    static void delete(Path p) throws IOException {
        if (!Files.exists(p)) return;
        try (Stream<Path> walk = Files.walk(p)) {
            for (Path f : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(f);
        }
    }
}
