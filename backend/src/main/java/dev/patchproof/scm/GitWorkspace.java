package dev.patchproof.scm;

import dev.patchproof.exec.CommandRunner;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Git operations on one isolated working copy, using the git CLI. Credentials are passed per command as an
 * HTTP header and are never written into the working copy's config, which build steps can read.
 */
public final class GitWorkspace {

    private static final Duration TIMEOUT = Duration.ofMinutes(5);

    private final CommandRunner runner;
    private final Path dir;
    private final Path log;
    private final String token;

    public GitWorkspace(CommandRunner runner, Path dir, Path log, String token) {
        this.runner = runner;
        this.dir = dir;
        this.log = log;
        this.token = token;
    }

    public Path dir() {
        return dir;
    }

    /** Clones and checks out the exact base commit on a fresh branch. */
    public void cloneAt(String url, String commit, String branch) throws IOException {
        Files.createDirectories(dir.getParent());
        run(dir.getParent(), withAuth(url, "clone", "--no-tags", "--quiet", url, dir.getFileName().toString()));
        run(dir, List.of("git", "checkout", "--quiet", "-B", branch, commit));
        String head = output("rev-parse", "HEAD");
        if (!head.equals(commit)) {
            throw new IllegalStateException("checked out " + head + " instead of base commit " + commit);
        }
    }

    public String commit(List<Path> files, String message, String authorName, String authorEmail) throws IOException {
        List<String> add = new ArrayList<>(List.of("git", "add", "--"));
        files.forEach(f -> add.add(dir.relativize(f).toString()));
        run(dir, add);
        run(dir, List.of("git", "-c", "user.name=" + authorName, "-c", "user.email=" + authorEmail,
                "-c", "commit.gpgsign=false", "commit", "--quiet", "--no-verify", "-m", message));
        return output("rev-parse", "HEAD");
    }

    /** Force-pushes the candidate: the remediation branch always holds exactly the latest verified candidate. */
    public void forcePush(String url, String branch) throws IOException {
        run(dir, withAuth(url, "push", "--force", "--quiet", url, "HEAD:refs/heads/" + branch));
    }

    /** The commit a branch of a remote repository points at; empty when it cannot be read. */
    public static java.util.Optional<String> remoteHead(CommandRunner runner, String url, String branch, String token) {
        var out = runner.capture(authenticated(token, url, "ls-remote", "--", url, "refs/heads/" + branch), null, Duration.ofSeconds(60), 10_000);
        String sha = out.out().split("\\s", 2)[0];
        return out.ok() && sha.matches("[0-9a-f]{40}|[0-9a-f]{64}") ? java.util.Optional.of(sha) : java.util.Optional.empty();
    }

    private List<String> withAuth(String url, String... args) {
        return authenticated(token, url, args);
    }

    private static List<String> authenticated(String token, String url, String... args) {
        List<String> cmd = new ArrayList<>(List.of("git", "-c", "credential.helper=", "-c", "core.hooksPath=/dev/null"));
        if (token != null && !token.isBlank() && url.startsWith("https://")) {
            String basic = Base64.getEncoder().encodeToString(("x-access-token:" + token)
                    .getBytes(StandardCharsets.UTF_8));
            cmd.addAll(List.of("-c", "http.extraHeader=Authorization: Basic " + basic));
        }
        cmd.addAll(List.of(args));
        return cmd;
    }

    /** The diff of the working tree against {@code base} (a commit, or HEAD), with stat-free unified output. */
    public String diff(String base) throws IOException {
        return text("diff", "--no-color", "--no-ext-diff", base);
    }

    /** Files changed in the working tree since HEAD, relative to the working copy. */
    public List<String> changedFiles() throws IOException {
        String out = text("diff", "--name-only", "HEAD");
        return out.isBlank() ? List.of() : List.of(out.split("\n"));
    }

    /** Discards uncommitted edits to tracked files. */
    public void restoreWorkingTree() {
        run(dir, List.of("git", "checkout", "--quiet", "--", "."));
    }

    public String head() throws IOException {
        return output("rev-parse", "HEAD");
    }

    /** Full output of a read-only git command (the runner's "$ command" header line is dropped). */
    private String text(String... args) throws IOException {
        Path out = Files.createTempFile("pp-git", ".out");
        try {
            List<String> cmd = new ArrayList<>(List.of("git"));
            cmd.addAll(List.of(args));
            var result = runner.run(cmd, dir, out, TIMEOUT);
            if (!result.ok()) throw new IllegalStateException("git " + args[0] + " failed");
            List<String> lines = Files.readAllLines(out);
            int start = 0;
            while (start < lines.size() && !lines.get(start).startsWith("$ ")) start++;
            return String.join("\n", lines.subList(Math.min(start + 1, lines.size()), lines.size())).strip();
        } finally {
            Files.deleteIfExists(out);
        }
    }

    private String output(String... args) throws IOException {
        Path out = Files.createTempFile("pp-git", ".out");
        try {
            List<String> cmd = new ArrayList<>(List.of("git"));
            cmd.addAll(List.of(args));
            var result = runner.run(cmd, dir, out, TIMEOUT);
            if (!result.ok()) throw new IllegalStateException("git " + args[0] + " failed");
            List<String> lines = Files.readAllLines(out);
            return lines.getLast().trim();
        } finally {
            Files.deleteIfExists(out);
        }
    }

    private void run(Path cwd, List<String> cmd) {
        var result = runner.run(cmd, cwd, log, TIMEOUT);
        if (!result.ok()) {
            throw new IllegalStateException("git " + cmd.stream().filter(a -> !a.startsWith("-") && !a.equals("git")
                    && !a.contains("=")).findFirst().orElse("") + " failed (exit " + result.exitCode() + "); see attempt log");
        }
    }
}
