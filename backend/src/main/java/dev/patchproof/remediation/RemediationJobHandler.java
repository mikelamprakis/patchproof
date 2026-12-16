package dev.patchproof.remediation;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.exec.BuildRunner;
import dev.patchproof.ecosystem.EcosystemAdapter;
import dev.patchproof.ecosystem.Ecosystems;
import dev.patchproof.integration.IntegrationModel;
import dev.patchproof.integration.IntegrationService;
import dev.patchproof.integration.IntegrationTester;
import dev.patchproof.inventory.ProjectLocator;
import dev.patchproof.exec.CommandRunner;
import dev.patchproof.jobs.JobHandler;
import dev.patchproof.jobs.JobQueue;
import dev.patchproof.remediation.RemediationModel.Build;
import dev.patchproof.remediation.RemediationModel.Evidence;
import dev.patchproof.remediation.RemediationModel.FindingInfo;
import dev.patchproof.remediation.RemediationModel.Plan;
import dev.patchproof.remediation.RemediationModel.Repair;
import dev.patchproof.remediation.RemediationModel.Verification;
import dev.patchproof.repair.BuildRepairer;
import dev.patchproof.scan.RunCoordinator;
import dev.patchproof.scm.GitHubClient;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * One repository's remediation: plan → clone at the pinned base commit → patch on an isolated branch → commit →
 * resolve and verify against OSV → build and test → push → open or update the PR and attach a commit status to
 * the exact candidate SHA. Each stage is persisted; a retry starts from a fresh working copy and reconciles the
 * branch and PR that may already exist on GitHub instead of creating duplicates.
 */
@Component
public class RemediationJobHandler implements JobHandler {

    private static final Logger log = LoggerFactory.getLogger(RemediationJobHandler.class);

    private record Attempt(long id, long runId, long repoId, long snapshotId, String status, String baseCommit) {}

    private record RepoInfo(String fullName, String defaultBranch, String cloneUrl, String buildCommand, String projectDir,
                            boolean aiRepair) {}

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final RemediationPlanner planner;
    private final CandidateVerifier verifier;
    private final BuildRunner builds;
    private final CommandRunner commands;
    private final GitHubClient github;
    private final GitHubTokenProvider tokens;
    private final RunCoordinator coordinator;
    private final PatchProofProperties props;
    private final BuildRepairer repairer;
    private final Ecosystems ecosystems;
    private final IntegrationService integration;

    public RemediationJobHandler(JdbcClient jdbc, ObjectMapper json, RemediationPlanner planner,
                                 CandidateVerifier verifier, BuildRunner builds, CommandRunner commands,
                                 GitHubClient github, GitHubTokenProvider tokens, RunCoordinator coordinator,
                                 PatchProofProperties props, BuildRepairer repairer, IntegrationService integration,
                                 Ecosystems ecosystems) {
        this.ecosystems = ecosystems;
        this.repairer = repairer;
        this.integration = integration;
        this.jdbc = jdbc;
        this.json = json;
        this.planner = planner;
        this.verifier = verifier;
        this.builds = builds;
        this.commands = commands;
        this.github = github;
        this.tokens = tokens;
        this.coordinator = coordinator;
        this.props = props;
    }

    @Override
    public String type() {
        return RunCoordinator.REMEDIATE_JOB;
    }

    @Override
    public void handle(JobQueue.Job job, Runnable heartbeat) throws Exception {
        long attemptId = json.readTree(job.payload()).get("attemptId").asLong();
        Attempt a = load(attemptId);
        if (a.status().equals("DONE")) return;
        RepoInfo repo = repo(a.repoId());
        Path dir = Path.of(props.workDir()).toAbsolutePath().normalize().resolve("attempts").resolve(String.valueOf(a.id()));
        Path workingCopy = dir.resolve("repo");
        Path logFile = dir.resolve("attempt.log");
        Files.createDirectories(dir);
        jdbc.sql("""
                        UPDATE remediation_attempt SET status = 'PLANNING', attempts = attempts + 1, error = NULL, repair = NULL,
                               started_at = COALESCE(started_at, now()), log_path = :log WHERE id = :id""")
                .param("log", logFile.toString()).param("id", a.id()).update();

        try {
            List<FindingInfo> findings = findings(a.repoId());
            if (findings.isEmpty()) {
                finish(a, "NO_ACTION", new Plan(List.of(), List.of()), null);
                return;
            }
            var decision = planner.decide(findings);
            if (decision.targets().isEmpty()) {
                Plan plan = new Plan(List.of(), decision.blockers());
                finish(a, decision.blockers().isEmpty() ? "NO_ACTION" : "BLOCKED", plan, null);
                return;
            }

            stage(a, "PATCHING");
            builds.stopLeftovers(workingCopy, logFile);
            deleteRecursively(workingCopy);
            String branch = props.remediation().branch();
            String cloneUrl = cloneUrl(repo);
            String token = cloneUrl.startsWith("https://") ? tokens.tokenFor(repo.fullName()) : null;
            GitWorkspace git = new GitWorkspace(commands, workingCopy, logFile, token);
            git.cloneAt(cloneUrl, a.baseCommit(), branch);
            // The tools run in the project folder (the root, or e.g. backend/ in a monorepo); paths stay repo-relative.
            Path project = ProjectLocator.resolve(workingCopy, repo.projectDir());
            EcosystemAdapter ecosystem = ecosystems.of(findings.getFirst().ecosystem());
            if (!ecosystem.isProject(project)) {
                throw new IllegalStateException("The project folder no longer holds a project of the kind that was scanned: "
                        + ecosystem.describe() + ". Take the inventory again.");
            }
            Plan plan = ecosystem.apply(workingCopy, project, decision, logFile, heartbeat);
            if (plan.changes().isEmpty()) {
                finish(a, "BLOCKED", plan, null);
                return;
            }
            String patchSha = git.commit(RemediationPlanner.changedFiles(workingCopy, plan), commitMessage(plan),
                    props.remediation().commitAuthorName(), props.remediation().commitAuthorEmail());
            jdbc.sql("""
                            UPDATE remediation_attempt SET plan = :plan::jsonb, branch = :branch, patch_commit = :sha
                            WHERE id = :id""")
                    .param("plan", json.writeValueAsString(plan)).param("branch", branch).param("sha", patchSha)
                    .param("id", a.id()).update();
            heartbeat.run();

            stage(a, "RESOLVING");
            Verification verification = verifier.verify(ecosystem, project, logFile, plan, findings);
            save(a, "verification", verification);
            heartbeat.run();

            stage(a, "BUILDING");
            Build build = verification.resolved() ? build(ecosystem, workingCopy, project, logFile, repo)
                    : new Build("NOT_RUN", ecosystem.build(project, command(repo)).describe(), builds.mode(), "dependency-resolution", 0, List.of(),
                    List.of(), "Skipped because the patched project could not be resolved.");
            save(a, "build", build);
            heartbeat.run();

            Repair repair = null;
            if (repo.aiRepair() && BuildRepairer.repairable(build)) {
                if (!repairer.available()) {
                    repair = new Repair("UNAVAILABLE", null, "AI repair is on for this repository, but no repair "
                            + "provider is configured (patchproof.repair.provider).", build.failedStage(), build.errorExcerpt(), List.of(),
                            null, null, List.of(), List.of());
                } else {
                    stage(a, "REPAIRING");
                    var result = repairer.repair(new BuildRepairer.Context(workingCopy, project, git, a.baseCommit(), plan,
                            build, () -> build(ecosystem, workingCopy, project, logFile, repo),
                            props.remediation().commitAuthorName(), props.remediation().commitAuthorEmail(), heartbeat, ecosystem.ecosystem()));
                    repair = result.repair();
                    build = result.build();
                    if (result.commit() != null) {
                        patchSha = result.commit();
                        jdbc.sql("UPDATE remediation_attempt SET patch_commit = :sha WHERE id = :id")
                                .param("sha", patchSha).param("id", a.id()).update();
                    }
                    save(a, "build", build);
                }
                save(a, "repair", repair);
                heartbeat.run();
            }

            // Run the exact jars of this build next to the current versions of the services it talks to.
            List<IntegrationModel.Result> tests = List.of();
            if (integration.covers(a.repoId())) {
                stage(a, "TESTING");
                var candidate = verification.passed() && build.passed() ? new IntegrationTester.Candidate(a.repoId(), repo.fullName(),
                        patchSha, a.baseCommit(), workingCopy, project, build.artifacts()) : null;
                if (candidate != null && integration.needsPushedCommit(a.repoId())) {
                    git.forcePush(cloneUrl, branch);
                    github.createStatus(repo.fullName(), patchSha, "pending", "Integration tests are running",
                            props.publicUrl() + "/scans/" + a.runId());
                }
                tests = integration.verify(a.id(), a.repoId(), candidate, logFile, heartbeat);
                heartbeat.run();
            }

            stage(a, "PUBLISHING");
            boolean ready = verification.passed() && build.passed()
                    && (repair == null || repair.needsReview().isEmpty())
                    && tests.stream().noneMatch(IntegrationModel.Result::blocksPullRequest);
            git.forcePush(cloneUrl, branch);
            long prId = publish(a, repo, plan, verification, build, repair, tests, ready, patchSha, findings);
            jdbc.sql("UPDATE remediation_attempt SET pull_request_id = :pr WHERE id = :id")
                    .param("pr", prId).param("id", a.id()).update();
            finish(a, ready ? "PR_READY" : "PR_DRAFT", plan, null);
        } catch (Exception e) {
            jdbc.sql("UPDATE remediation_attempt SET error = :e WHERE id = :id")
                    .param("e", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage())
                    .param("id", a.id()).update();
            throw e;
        } finally {
            deleteRecursively(workingCopy);
        }
    }

    @Override
    public void onPermanentFailure(JobQueue.Job job, Exception cause) {
        long attemptId = json.readTree(job.payload()).get("attemptId").asLong();
        Attempt a = load(attemptId);
        jdbc.sql("""
                        UPDATE remediation_attempt SET status = 'DONE', outcome = 'FAILED', completed_at = now(),
                               error = COALESCE(error, :e) WHERE id = :id""")
                .param("e", cause.toString()).param("id", a.id()).update();
        coordinator.attemptFinished(a.runId());
    }

    // --- stages -------------------------------------------------------------------------------------------------

    private Build build(EcosystemAdapter ecosystem, Path workingCopy, Path project, Path logFile, RepoInfo repo) throws IOException {
        var plan = ecosystem.build(project, command(repo));
        String runner = builds.mode().equals("docker") ? "docker " + ecosystem.sandbox().image() : "local";
        long millis = 0;
        for (var step : plan.steps()) {
            long before = Files.exists(logFile) ? Files.readAllLines(logFile).size() : 0;
            var result = builds.run(ecosystem.sandbox(), project, step.command(), logFile, props.remediation().buildTimeout());
            millis += result.duration().toMillis();
            if (result.ok()) continue;
            List<String> lines = Files.readAllLines(logFile);
            var analysis = ecosystem.analyze(step.stage(), lines.subList((int) Math.min(before, lines.size()), lines.size()));
            // Make paths project-relative. Tools may print the real path (e.g. /private/var/... for /var/... on macOS).
            String root = project.toString() + "/";
            String realRoot = project.toRealPath().toString() + "/";
            List<String> excerpt = analysis.excerpt().stream()
                    .map(l -> l.replace(realRoot, "").replace(root, "").replace("/workspace/", "")).toList();
            return new Build(result.timedOut() ? "TIMED_OUT" : "FAILED", plan.describe(), runner,
                    result.timedOut() ? "timeout" : analysis.failedStage(), millis, excerpt, List.of(),
                    analysis.failedModule() == null ? null : "failed in module " + analysis.failedModule());
        }
        return new Build("PASSED", plan.describe(), runner, null, millis, List.of(), ecosystem.artifacts(workingCopy, project), plan.note());
    }

    private long publish(Attempt a, RepoInfo repo, Plan plan, Verification v, Build b, Repair repair, List<IntegrationModel.Result> tests, boolean ready,
                         String patchSha, List<FindingInfo> findings) {
        String branch = props.remediation().branch();
        String runUrl = props.publicUrl() + "/scans/" + a.runId();
        String title = PullRequestRenderer.title(plan);
        String body = PullRequestRenderer.body(new PullRequestRenderer.Input(repo.fullName(), a.runId(), runUrl,
                a.baseCommit(), patchSha, plan, v, b, repair, tests, ready, findings));

        // Reconcile first: a previous attempt may have created the PR before failing.
        var existing = github.findOpenByHead(repo.fullName(), branch);
        GitHubClient.PullRequest pr;
        if (existing.isPresent()) {
            pr = github.update(repo.fullName(), existing.get().number(), title, body);
            if (pr.draft() == ready) {
                github.setDraft(repo.fullName(), pr.nodeId(), !ready);
            }
        } else {
            pr = github.create(repo.fullName(), title, branch, repo.defaultBranch(), body, !ready);
        }
        boolean tested = !tests.isEmpty() && tests.stream().allMatch(IntegrationModel.Result::passed);
        String description = ready ? "Upgrade verified: advisories cleared, build passed"
                + (repair != null && repair.repaired() ? " after automated repair" : "")
                + (tested ? ", integration tests passed" : "")
                : "Not ready: " + String.join("; ", PullRequestRenderer.draftReasons(v, b, repair, tests));
        if (description.length() > 140) description = description.substring(0, 139) + "…";
        github.createStatus(repo.fullName(), patchSha, ready ? "success" : "failure", description, runUrl);

        return jdbc.sql("""
                        INSERT INTO pull_request (repository_id, number, node_id, url, head_branch, head_sha, draft, state,
                                                  attempt_id, updated_at)
                        VALUES (:repo, :n, :node, :url, :branch, :sha, :draft, 'open', :attempt, now())
                        ON CONFLICT (repository_id, number) DO UPDATE SET head_sha = EXCLUDED.head_sha,
                            draft = EXCLUDED.draft, state = 'open', attempt_id = EXCLUDED.attempt_id, updated_at = now()
                        RETURNING id""")
                .param("repo", a.repoId()).param("n", pr.number()).param("node", pr.nodeId()).param("url", pr.htmlUrl())
                .param("branch", branch).param("sha", patchSha).param("draft", !ready).param("attempt", a.id())
                .query(Long.class).single();
    }

    private void finish(Attempt a, String outcome, Plan plan, String error) {
        jdbc.sql("""
                        UPDATE remediation_attempt SET status = 'DONE', outcome = :o, plan = :plan::jsonb, error = :e,
                               completed_at = now() WHERE id = :id""")
                .param("o", outcome).param("plan", json.writeValueAsString(plan)).param("e", error)
                .param("id", a.id()).update();
        log.info("Remediation attempt {} for repository {} finished: {}", a.id(), a.repoId(), outcome);
        coordinator.attemptFinished(a.runId());
    }

    // --- data ---------------------------------------------------------------------------------------------------

    private Attempt load(long id) {
        return jdbc.sql("""
                        SELECT id, scan_run_id, repository_id, snapshot_id, status, base_commit
                        FROM remediation_attempt WHERE id = :id""").param("id", id)
                .query((rs, n) -> new Attempt(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4),
                        rs.getString(5), rs.getString(6))).single();
    }

    private RepoInfo repo(long id) {
        return jdbc.sql("""
                        SELECT full_name, default_branch, clone_url, build_command,
                               COALESCE(project_dir, detected_project_dir, ''), ai_repair FROM repository WHERE id = :id""")
                .param("id", id).query((rs, n) -> new RepoInfo(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getBoolean(6))).single();
    }

    /** Open findings with their latest dependency paths and the advisory facts the PR and reports cite. */
    List<FindingInfo> findings(long repoId) {
        return jdbc.sql("""
                        SELECT f.id, f.canonical_advisory_id, f.ecosystem, f.package_name, f.version,
                               f.fixed_versions::text AS fixes, a.summary, a.raw -> 'database_specific' ->> 'severity' AS severity,
                               a.refs::text AS refs,
                               (SELECT COALESCE(json_agg(DISTINCT al.alias), '[]') FROM advisory g
                                JOIN advisory_alias al ON al.advisory_id = g.id
                                WHERE g.canonical_id = f.canonical_advisory_id)::text AS aliases,
                               (SELECT COALESCE(json_agg(json_build_object('path', o.path, 'scope', o.scope)), '[]')
                                FROM finding_occurrence o
                                WHERE o.finding_id = f.id AND o.snapshot_id = f.last_seen_snapshot_id)::text AS paths
                        FROM finding f LEFT JOIN advisory a ON a.id = f.canonical_advisory_id
                        WHERE f.repository_id = :repo AND f.status = 'OPEN'
                          AND f.ecosystem = (SELECT s.ecosystem FROM repository r JOIN dependency_snapshot s
                                             ON s.id = r.current_snapshot_id WHERE r.id = :repo)
                        ORDER BY f.package_name, f.version, f.canonical_advisory_id""")
                .param("repo", repoId)
                .query((rs, n) -> {
                    List<String> fixes = new ArrayList<>();
                    json.readTree(rs.getString("fixes")).forEach(x -> fixes.add(x.asString()));
                    List<String> aliases = new ArrayList<>();
                    json.readTree(rs.getString("aliases")).forEach(x -> aliases.add(x.asString()));
                    List<List<String>> paths = new ArrayList<>();
                    List<String> scopes = new ArrayList<>();
                    for (JsonNode o : json.readTree(rs.getString("paths"))) {
                        List<String> p = new ArrayList<>();
                        o.get("path").forEach(x -> p.add(x.asString()));
                        paths.add(p);
                        scopes.add(o.get("scope").asString());
                    }
                    List<Evidence> refs = new ArrayList<>();
                    if (rs.getString("refs") != null) {
                        List<JsonNode> all = new ArrayList<>();
                        json.readTree(rs.getString("refs")).forEach(all::add);
                        all.sort(Comparator.comparingInt(r -> switch (r.path("type").asString("")) {
                            case "FIX" -> 0;
                            case "ADVISORY" -> 1;
                            case "WEB" -> 2;
                            default -> 3;
                        }));
                        for (JsonNode r : all) {
                            String url = r.path("url").asString("");
                            if (url.startsWith("https://")) {
                                refs.add(new Evidence(r.path("type").asString("WEB").toLowerCase() + ": " + host(url), url));
                            }
                        }
                    }
                    return new FindingInfo(rs.getLong("id"), rs.getString("canonical_advisory_id"), aliases,
                            rs.getString("severity"), rs.getString("summary"), rs.getString("ecosystem"),
                            rs.getString("package_name"), rs.getString("version"), fixes, paths, scopes, refs);
                }).list();
    }

    private void stage(Attempt a, String stage) {
        jdbc.sql("UPDATE remediation_attempt SET status = :s WHERE id = :id").param("s", stage).param("id", a.id()).update();
    }

    private void save(Attempt a, String column, Object value) {
        jdbc.sql("UPDATE remediation_attempt SET " + column + " = :v::jsonb WHERE id = :id")
                .param("v", json.writeValueAsString(value)).param("id", a.id()).update();
    }

    private String cloneUrl(RepoInfo repo) {
        return repo.cloneUrl() != null ? repo.cloneUrl() : props.github().webUrl() + "/" + repo.fullName() + ".git";
    }

    /** The operator's own build command, or null for the ecosystem's default. */
    private static String command(RepoInfo repo) {
        return repo.buildCommand() != null && !repo.buildCommand().isBlank() ? repo.buildCommand() : null;
    }

    private static String commitMessage(Plan plan) {
        StringBuilder msg = new StringBuilder(PullRequestRenderer.title(plan)).append("\n\n");
        plan.changes().forEach(c -> msg.append("- ").append(c.packageName()).append(" ").append(c.fromVersion())
                .append(" -> ").append(c.toVersion()).append(" (").append(String.join(", ", c.advisories())).append(")\n"));
        return msg.toString();
    }

    private static String host(String url) {
        try {
            return java.net.URI.create(url).getHost();
        } catch (IllegalArgumentException e) {
            return "link";
        }
    }

    private static void deleteRecursively(Path p) throws IOException {
        if (!Files.exists(p)) return;
        try (Stream<Path> walk = Files.walk(p)) {
            for (Path f : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(f);
        }
    }
}
