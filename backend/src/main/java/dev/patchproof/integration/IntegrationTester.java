package dev.patchproof.integration;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.exec.BuildRunner;
import dev.patchproof.exec.CommandRunner;
import dev.patchproof.integration.IntegrationModel.Check;
import dev.patchproof.integration.IntegrationModel.Config;
import dev.patchproof.integration.IntegrationModel.Dependency;
import dev.patchproof.integration.IntegrationModel.Handshake;
import dev.patchproof.integration.IntegrationModel.Result;
import dev.patchproof.integration.IntegrationModel.Service;
import dev.patchproof.integration.IntegrationModel.SuiteResult;
import dev.patchproof.integration.IntegrationModel.TestedService;
import dev.patchproof.remediation.BuiltArtifacts;
import dev.patchproof.remediation.RemediationModel.Artifact;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Carries out one integration test: starts the exact upgraded jar next to the current versions of the other
 * services, makes the handshakes, runs the optional test command, and removes everything again. When the upgraded
 * combination fails, the same test runs once more without the upgrade, to tell whether the upgrade is the cause.
 */
@Component
public class IntegrationTester {

    private static final Logger log = LoggerFactory.getLogger(IntegrationTester.class);
    private static final int MAX_RESPONSE = 2000;

    /** The verified build of an upgraded repository. artifacts are the digests recorded by that build. */
    public record Candidate(long repositoryId, String repository, String commit, String baseCommit, Path workingCopy,
                            Path project, List<Artifact> artifacts) {}

    public record Request(long runId, Long setupId, String setupName, int setupVersion, boolean required, Config config,
                          Candidate candidate, Path log, Runnable heartbeat) {}

    /** A problem that ends the test early. candidate: the upgraded service itself is to blame. */
    private static final class Stopped extends RuntimeException {
        final String stage;
        final boolean candidate;
        final List<String> excerpt;

        Stopped(String stage, String message, boolean candidate, List<String> excerpt) {
            super(message);
            this.stage = stage;
            this.candidate = candidate;
            this.excerpt = excerpt;
        }
    }

    private final CommandRunner commands;
    private final BuildRunner builds;
    private final CurrentVersions current;
    private final CiTester ci;
    private final PatchProofProperties props;
    private final String owner;

    public IntegrationTester(CommandRunner commands, BuildRunner builds, CurrentVersions current, CiTester ci,
                             PatchProofProperties props) {
        this.ci = ci;
        this.commands = commands;
        this.builds = builds;
        this.current = current;
        this.props = props;
        // Several PatchProof instances can share one Docker; each only ever removes its own containers.
        this.owner = HexFormat.of().toHexDigits(Path.of(props.workDir()).toAbsolutePath().normalize().toString().hashCode());
    }

    @EventListener(ApplicationReadyEvent.class)
    void removeLeftovers() {
        Thread.ofVirtual().start(() -> {
            try {
                ContainerEnvironment.removeLeftovers(commands, owner);
            } catch (RuntimeException e) {
                log.debug("No Docker to clean up: {}", e.toString());
            }
        });
    }

    public String unavailable() {
        return ContainerEnvironment.unavailable(commands);
    }

    public Result run(Request r) {
        long started = System.nanoTime();
        Result result = once(r, r.candidate(), started);
        if (r.candidate() == null || !"FAILED".equals(result.status())) return result;
        if (r.config().ci() != null && !r.config().ci().compare()) return result;
        note(r.log(), "The test failed. Running it again without the upgrade, to see whether the upgrade is the cause.");
        Result before = once(r, null, System.nanoTime());
        note(r.log(), "Without the upgrade: " + before.status().toLowerCase(Locale.ROOT));
        String cause = switch (before.status()) {
            case "PASSED" -> "The same test passes without the upgrade, so the upgrade causes this failure.";
            case "FAILED" -> "The same test also fails without the upgrade, so this problem is not new.";
            default -> "The test could not be repeated without the upgrade, so the cause is not certain.";
        };
        String note = result.note() == null ? cause : result.note() + " " + cause;
        return new Result(result.runId(), result.setupId(), result.setupName(), result.setupVersion(), result.required(),
                result.status(), result.failedStage(), note, result.services(), result.checks(), result.suite(),
                before.status(), result.errorExcerpt(), millis(started), result.ci());
    }

    private Result once(Request r, Candidate candidate, long started) {
        Config c = r.config();
        if (c.ci() != null) return ci.once(r, candidate, started);
        List<TestedService> tested = new ArrayList<>();
        List<Check> checks = new ArrayList<>();
        SuiteResult suite = null;
        String status = "PASSED";
        String stage = null;
        String note = null;
        List<String> excerpt = List.of();
        Path dir = current.root().resolve("runs").resolve(r.runId() + (candidate == null ? "-current" : ""));
        ContainerEnvironment env = null;
        try {
            String missing = unavailable();
            if (missing != null) throw new Stopped("environment", missing, false, List.of());
            CurrentVersions.delete(dir);
            for (Service s : c.services()) {
                tested.add(prepare(s, candidate, dir.resolve(s.name()), r.log()));
                r.heartbeat().run();
            }
            for (Dependency d : c.dependencies()) tested.add(new TestedService(d.name(), "DEPENDENCY", null, null, null, null, d.image()));

            var p = props.integration();
            env = new ContainerEnvironment(commands, builds, new ContainerEnvironment.Limits(image(), p.cpus(), p.memory(),
                    p.requestTimeout(), p.pullTimeout()), owner, r.runId() + (candidate == null ? "c" : ""), c.allowInternet());
            start(env, c, candidate, r);
            for (Handshake h : c.handshakes()) {
                Check check = handshake(env, c, h);
                checks.add(check);
                note(r.log(), check.status() + "  " + check.name() + " (" + check.request() + ")"
                        + (check.failures().isEmpty() ? "" : ": " + String.join("; ", check.failures())));
                r.heartbeat().run();
            }
            List<String> failed = checks.stream().filter(x -> "FAILED".equals(x.status())).map(Check::name).toList();
            if (!failed.isEmpty()) {
                status = "FAILED";
                stage = "handshake";
                note = checks.size() == 1 ? "The handshake failed."
                        : failed.size() + " of " + checks.size() + " handshakes failed.";
            }
            if (c.suite() != null) {
                suite = failed.isEmpty() ? suite(env, c, candidate, dir.resolve("suite"), r.log())
                        : new SuiteResult(current.repository(c.suite().repositoryId()).fullName(), c.suite().command(), "NOT_RUN", 0);
                if (failed.isEmpty() && !"PASSED".equals(suite.status())) {
                    status = "FAILED";
                    stage = "test command";
                    note = "The test command " + ("TIMED_OUT".equals(suite.status()) ? "did not finish in time." : "failed.");
                }
            }
        } catch (Stopped e) {
            status = e.candidate ? "FAILED" : "BLOCKED";
            stage = e.stage;
            note = e.getMessage();
            excerpt = e.excerpt;
        } catch (IOException | RuntimeException e) {
            log.warn("Integration test {} stopped: {}", r.runId(), e.toString());
            status = "BLOCKED";
            stage = "environment";
            note = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        } finally {
            if (env != null) {
                try {
                    saveLogs(env, c, r.log());
                    env.close();
                } catch (RuntimeException e) {
                    log.warn("Could not remove the containers of integration test {}: {}", r.runId(), e.toString());
                }
            }
            try {
                CurrentVersions.delete(dir);
            } catch (IOException e) {
                log.warn("Could not delete {}: {}", dir, e.toString());
            }
        }
        if (note != null) note(r.log(), status + ": " + note);
        // Show every configured handshake, also the ones that never ran.
        for (Handshake h : c.handshakes().subList(checks.size(), c.handshakes().size())) {
            checks.add(notRun(h));
        }
        return new Result(r.runId(), r.setupId(), r.setupName(), r.setupVersion(), r.required(), status, stage, note,
                tested, checks, suite, null, excerpt, millis(started), null);
    }

    // --- steps ---------------------------------------------------------------------------------------------------

    /** Puts the service's exact jar at folder/app.jar. */
    private TestedService prepare(Service s, Candidate candidate, Path folder, Path logFile) throws IOException {
        boolean upgraded = candidate != null && candidate.repositoryId() == s.repositoryId();
        Path source;
        List<Artifact> artifacts;
        String repository;
        String commit;
        if (upgraded) {
            source = candidate.workingCopy();
            artifacts = candidate.artifacts();
            repository = candidate.repository();
            commit = candidate.commit();
        } else {
            var repo = current.repository(s.repositoryId());
            note(logFile, "Preparing the current version of " + repo.fullName());
            var built = current.build(repo, repo.commit(), logFile);
            source = built.folder();
            artifacts = built.artifacts();
            repository = built.repository();
            commit = built.commit();
        }
        Artifact jar = choose(s, source, artifacts);
        Files.createDirectories(folder);
        Path copy = folder.resolve("app.jar");
        Files.copy(source.resolve(jar.path()), copy);
        if (!BuiltArtifacts.sha256(copy).equals(jar.sha256())) {
            throw new IllegalStateException("The jar of " + s.name() + " is not the one that was built (its SHA-256 differs).");
        }
        note(logFile, s.name() + ": " + repository + "@" + commit.substring(0, 12) + " " + jar.path() + " sha256 " + jar.sha256()
                + (upgraded ? " (upgraded)" : " (current)"));
        return new TestedService(s.name(), upgraded ? "CANDIDATE" : "CURRENT", repository, commit, jar.path(), jar.sha256(), null);
    }

    private static Artifact choose(Service s, Path source, List<Artifact> artifacts) {
        if (s.artifact() != null) {
            return artifacts.stream().filter(a -> a.path().equals(s.artifact())).findFirst().orElseThrow(() ->
                    new IllegalStateException("The build of " + s.name() + " has no " + s.artifact() + "."));
        }
        List<Artifact> runnable = artifacts.stream().filter(a -> a.path().endsWith(".jar"))
                .filter(a -> BuiltArtifacts.runnable(source.resolve(a.path()))).toList();
        if (runnable.size() == 1) return runnable.getFirst();
        throw new IllegalStateException(runnable.isEmpty()
                ? "The build of " + s.name() + " has no jar that \"java -jar\" can start. Containers can only start Java services; use \"Your CI\" for others."
                : "The build of " + s.name() + " has several runnable jars (" + String.join(", ", runnable.stream().map(Artifact::path).toList())
                + "). Set which one to use in the setup.");
    }

    private void start(ContainerEnvironment env, Config c, Candidate candidate, Request r) {
        Duration timeout = Duration.ofSeconds(c.startupSeconds());
        for (Dependency d : c.dependencies()) env.startImage(d.name(), d.image(), d.env());
        for (Dependency d : c.dependencies()) await(env, d.name(), d.port(), null, timeout, false, r);
        Path dir = current.root().resolve("runs").resolve(r.runId() + (candidate == null ? "-current" : ""));
        for (Service s : c.services()) env.startJar(s.name(), dir.resolve(s.name()), s.port(), s.env());
        for (Service s : c.services()) {
            await(env, s.name(), s.port(), s.healthPath(), timeout, candidate != null && candidate.repositoryId() == s.repositoryId(), r);
        }
    }

    private static void await(ContainerEnvironment env, String name, int port, String health, Duration timeout,
                              boolean upgraded, Request r) {
        if (env.awaitReady(name, port, health, timeout, r.heartbeat())) {
            note(r.log(), name + " is ready");
            return;
        }
        List<String> tail = env.logs(name, 20).lines().map(l -> l.length() > 300 ? l.substring(0, 300) + "…" : l).toList();
        throw new Stopped("startup", (upgraded ? "The upgraded " : "") + name + " did not become ready within " + timeout.toSeconds()
                + " s (" + (health == null ? "port " + port : health + " on port " + port) + ").", upgraded, tail);
    }

    private Check handshake(ContainerEnvironment env, Config c, Handshake h) {
        Service s = c.services().stream().filter(x -> x.name().equals(h.service())).findFirst().orElseThrow();
        long t = System.nanoTime();
        var response = env.request(h.method(), "http://" + s.name() + ":" + s.port() + h.path(), h.headers(), h.body());
        return judge(h, response.status(), response.body(), response.error(), millis(t));
    }

    static Check notRun(Handshake h) {
        return new Check(h.name(), h.service(), h.method() + " " + h.path(), "NOT_RUN", h.expectedStatus(), null, List.of(), null, 0);
    }

    /** Compares one answer with what the operator expects. status is null when there was no answer. */
    static Check judge(Handshake h, Integer status, String answer, String error, long durationMs) {
        List<String> failures = new ArrayList<>();
        if (status == null) failures.add("no response from " + h.service() + " (" + error + ")");
        else if (status != h.expectedStatus()) failures.add("answered with status " + status + ", expected " + h.expectedStatus());
        // After a wrong status the body is an error page; listing every missing field would only add noise.
        else failures.addAll(Expectations.failures(answer, h.expectations()));
        String body = answer.length() > MAX_RESPONSE ? answer.substring(0, MAX_RESPONSE) + "…" : answer;
        return new Check(h.name(), h.service(), h.method() + " " + h.path(), failures.isEmpty() ? "PASSED" : "FAILED",
                h.expectedStatus(), status, failures, body.replace("\0", ""), durationMs);
    }

    private SuiteResult suite(ContainerEnvironment env, Config c, Candidate candidate, Path checkout, Path logFile) throws IOException {
        long repoId = c.suite().repositoryId();
        boolean upgraded = candidate != null && candidate.repositoryId() == repoId;
        var repo = current.repository(repoId);
        Path project = upgraded ? candidate.project() : current.checkout(repo, repo.commit(), checkout, logFile);
        Map<String, String> vars = new LinkedHashMap<>();
        for (Service s : c.services()) {
            vars.put(s.name().toUpperCase(Locale.ROOT).replace('-', '_') + "_URL", "http://" + s.name() + ":" + s.port());
        }
        note(logFile, "Running the test command in " + repo.fullName() + ": " + c.suite().command());
        var result = env.runSuite(project, BuildRunner.parse(c.suite().command()), vars, props.runner().cacheVolume(),
                props.runner().memory(), logFile, props.integration().suiteTimeout());
        return new SuiteResult(repo.fullName(), c.suite().command(),
                result.ok() ? "PASSED" : result.timedOut() ? "TIMED_OUT" : "FAILED", result.duration().toMillis());
    }

    private static void saveLogs(ContainerEnvironment env, Config c, Path logFile) {
        for (Service s : c.services()) note(logFile, "--- last output of " + s.name() + " ---\n" + env.logs(s.name(), 100));
        for (Dependency d : c.dependencies()) note(logFile, "--- last output of " + d.name() + " ---\n" + env.logs(d.name(), 30));
    }

    private String image() {
        String own = props.integration().image();
        return own == null || own.isBlank() ? props.runner().image() : own;
    }

    static void note(Path logFile, String text) {
        try {
            Files.createDirectories(logFile.getParent());
            Files.writeString(logFile, "\n[integration] " + text + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.warn("Could not write {}: {}", logFile, e.toString());
        }
    }

    private static long millis(long nanos) {
        return (System.nanoTime() - nanos) / 1_000_000;
    }
}
