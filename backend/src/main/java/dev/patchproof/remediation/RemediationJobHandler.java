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
import dev.patchproof.remediation.RemediationModel.Blocker;
import dev.patchproof.remediation.RemediationModel.Build;
import dev.patchproof.remediation.RemediationModel.Evidence;
import dev.patchproof.remediation.RemediationModel.FindingInfo;
import dev.patchproof.remediation.RemediationModel.Plan;
import dev.patchproof.remediation.RemediationModel.ProjectBuild;
import dev.patchproof.remediation.RemediationModel.Repair;
import dev.patchproof.remediation.RemediationModel.Verification;
import dev.patchproof.remediation.RemediationPlanner.Decision;
import dev.patchproof.repair.BuildRepairer;
import dev.patchproof.repair.RepairSettings;
import dev.patchproof.repository.Projects;
import dev.patchproof.repository.Projects.Project;
import dev.patchproof.scan.RunCoordinator;
import dev.patchproof.scm.GitHubClient;
import dev.patchproof.scm.GitHubTokenProvider;
import dev.patchproof.scm.GitWorkspace;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

    private record RepoInfo(String fullName, String defaultBranch, String cloneUrl, boolean aiRepair) {}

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
    private final RepairSettings repairSettings;
    private final Ecosystems ecosystems;
    private final IntegrationService integration;
    private final Projects projects;

    public RemediationJobHandler(JdbcClient jdbc, ObjectMapper json, RemediationPlanner planner,
                                 CandidateVerifier verifier, BuildRunner builds, CommandRunner commands,
                                 GitHubClient github, GitHubTokenProvider tokens, RunCoordinator coordinator,
                                 PatchProofProperties props, RepairSettings repairSettings, IntegrationService integration,
                                 Ecosystems ecosystems, Projects projects) {
        this.projects = projects;
        this.ecosystems = ecosystems;
        this.repairSettings = repairSettings;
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
            // Each project is planned, patched, resolved and built on its own; the pull request holds all of them.
            List<Project> covered = projects.covered(a.repoId());
            boolean several = covered.size() > 1;
            Map<Project, Decision> decisions = new LinkedHashMap<>();
            Map<Project, List<FindingInfo>> open = new LinkedHashMap<>();
            for (Project p : covered) {
                List<FindingInfo> its = findings(a.repoId(), p);
                if (its.isEmpty()) continue;
                open.put(p, its);
                Decision decision = planner.decide(its);
                decisions.put(p, readable(a.snapshotId(), p) ? decision : unreadable(decision));
            }
            if (decisions.values().stream().allMatch(d -> d.targets().isEmpty())) {
                Map<Project, Plan> blocked = new LinkedHashMap<>();
                decisions.forEach((p, d) -> blocked.put(p, new Plan(List.of(), d.blockers())));
                Plan plan = plan(blocked, several);
                finish(a, plan.blockers().isEmpty() ? "NO_ACTION" : "BLOCKED", plan, null);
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
            Map<Project, Plan> plans = new LinkedHashMap<>();
            for (var d : decisions.entrySet()) {
                Path folder = ProjectLocator.resolve(workingCopy, d.getKey().dir());
                EcosystemAdapter ecosystem = ecosystems.of(d.getKey().ecosystem());
                if (!ecosystem.isProject(folder)) {
                    throw new IllegalStateException("The project folder " + d.getKey().label() + " no longer holds a project of the kind "
                            + "that was scanned: " + ecosystem.describe() + ". Take the inventory again.");
                }
                plans.put(d.getKey(), d.getValue().targets().isEmpty() ? new Plan(List.of(), d.getValue().blockers())
                        : ecosystem.apply(workingCopy, folder, d.getValue(), logFile, heartbeat));
            }
            Plan plan = plan(plans, several);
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
            Map<Project, Verification> verifications = new LinkedHashMap<>();
            for (var p : plans.entrySet()) {
                if (p.getValue().changes().isEmpty()) continue;
                verifications.put(p.getKey(), verifier.verify(ecosystems.of(p.getKey().ecosystem()),
                        ProjectLocator.resolve(workingCopy, p.getKey().dir()), logFile, p.getValue(), open.get(p.getKey())));
                heartbeat.run();
            }
            Verification verification = several ? ProjectResults.verification(verifications) : verifications.values().iterator().next();
            save(a, "verification", verification);

            stage(a, "BUILDING");
            // Integration tests in containers start this repository's jars, also when only its frontend was upgraded.
            boolean needsJars = integration.startsContainers(a.repoId());
            Map<Project, Build> results = new LinkedHashMap<>();
            for (Project p : covered) {
                Verification its = verifications.get(p);
                if (its == null && !(needsJars && p.ecosystem().equals("Maven"))) continue;
                results.put(p, its == null || its.resolved() ? build(p, workingCopy, logFile)
                        : new Build("NOT_RUN", ecosystems.of(p.ecosystem()).build(ProjectLocator.resolve(workingCopy, p.dir()), p.buildCommand())
                        .describe(), builds.mode(), "dependency-resolution", 0, List.of(), List.of(),
                        "Skipped because the patched project could not be resolved."));
                heartbeat.run();
            }
            Build build = build(results, verifications.keySet(), several);
            save(a, "build", build);

            Repair repair = null;
            List<Project> broken = results.entrySet().stream().filter(e -> !e.getValue().passed()).map(Map.Entry::getKey).toList();
            // Only a project this pull request changes: an older problem elsewhere is not the upgrade's doing.
            if (repo.aiRepair() && broken.stream().anyMatch(p -> verifications.containsKey(p) && BuildRepairer.repairable(results.get(p)))) {
                Project project = broken.getFirst();
                Build failed = results.get(project);
                BuildRepairer repairer = repairSettings.repairer();
                if (!repairer.available() || broken.size() > 1) {
                    repair = new Repair("UNAVAILABLE", null, broken.size() > 1
                            ? "The builds of " + broken.size() + " projects fail. AI repair only helps when a single project is broken."
                            : "AI repair is on for this repository, but no model is set up yet: choose one on the AI repair page.",
                            failed.failedStage(), failed.errorExcerpt(), List.of(), null, null, List.of(), List.of());
                } else {
                    stage(a, "REPAIRING");
                    var result = repairer.repair(new BuildRepairer.Context(workingCopy, ProjectLocator.resolve(workingCopy, project.dir()),
                            git, a.baseCommit(), plans.get(project), failed, () -> build(project, workingCopy, logFile),
                            props.remediation().commitAuthorName(), props.remediation().commitAuthorEmail(), heartbeat, project.ecosystem()));
                    repair = result.repair();
                    results.put(project, result.build());
                    build = build(results, verifications.keySet(), several);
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
                        patchSha, a.baseCommit(), workingCopy, ProjectLocator.resolve(workingCopy, covered.getFirst().dir()), build.artifacts()) : null;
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
            long prId = publish(a, repo, plan, verification, build, repair, tests, ready, patchSha,
                    open.values().stream().flatMap(List::stream).toList());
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

    /** Whether the snapshot holds what this project needs at its own commit, not dependencies kept from an earlier one. */
    private boolean readable(long snapshotId, Project p) {
        return jdbc.sql("""
                        SELECT count(*) FROM snapshot_module
                        WHERE snapshot_id = :s AND project_dir = :dir AND ecosystem = :eco AND resolved_commit IS NOT NULL""")
                .param("s", snapshotId).param("dir", p.dir()).param("eco", p.ecosystem()).query(Integer.class).single() == 0;
    }

    /** Nothing can be upgraded in files that cannot be read; the repository's other projects carry on. */
    private static Decision unreadable(Decision d) {
        List<Blocker> blockers = new ArrayList<>(d.blockers());
        for (var t : d.targets()) {
            blockers.add(new Blocker(t.packageName(), t.fromVersion(), RemediationPlanner.ids(t.findings()),
                    RemediationPlanner.aliases(t.findings()), "Version " + t.toVersion() + " fixes this, but this project's dependencies "
                    + "could not be read at the current commit. See the repository's inventory note.", t.evidence()));
        }
        return new Decision(List.of(), blockers);
    }

    private static Plan plan(Map<Project, Plan> plans, boolean several) {
        if (several) return ProjectResults.plan(plans);
        return plans.isEmpty() ? new Plan(List.of(), List.of()) : plans.values().iterator().next();
    }

    private static Build build(Map<Project, Build> results, Set<Project> changed, boolean several) {
        if (!several) return results.values().iterator().next();
        return ProjectResults.build(results.entrySet().stream().map(e -> new ProjectBuild(e.getKey().dir(), e.getKey().ecosystem(),
                changed.contains(e.getKey()), e.getValue())).toList());
    }

    private Build build(Project p, Path workingCopy, Path logFile) throws IOException {
        EcosystemAdapter ecosystem = ecosystems.of(p.ecosystem());
        Path project = ProjectLocator.resolve(workingCopy, p.dir());
        var plan = ecosystem.build(project, p.buildCommand());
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
                        SELECT full_name, default_branch, clone_url, ai_repair FROM repository WHERE id = :id""")
                .param("id", id).query((rs, n) -> new RepoInfo(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getBoolean(4))).single();
    }

    /** One project's open findings, with their latest dependency paths in it, and the advisory facts the PR and reports cite. */
    private List<FindingInfo> findings(long repoId, Project project) {
        return jdbc.sql("""
                        SELECT f.id, f.canonical_advisory_id, f.ecosystem, f.package_name, f.version,
                               f.fixed_versions::text AS fixes, a.summary, a.raw -> 'database_specific' ->> 'severity' AS severity,
                               a.refs::text AS refs,
                               (SELECT COALESCE(json_agg(DISTINCT al.alias), '[]') FROM advisory g
                                JOIN advisory_alias al ON al.advisory_id = g.id
                                WHERE g.canonical_id = f.canonical_advisory_id)::text AS aliases,
                               (SELECT COALESCE(json_agg(json_build_object('path', o.path, 'scope', o.scope)), '[]')
                                FROM finding_occurrence o
                                WHERE o.finding_id = f.id AND o.snapshot_id = f.last_seen_snapshot_id
                                  AND o.project_dir = :dir)::text AS paths
                        FROM finding f LEFT JOIN advisory a ON a.id = f.canonical_advisory_id
                        WHERE f.repository_id = :repo AND f.status = 'OPEN'
                          AND f.ecosystem = :eco
                          AND EXISTS (SELECT 1 FROM finding_occurrence o WHERE o.finding_id = f.id
                                      AND o.snapshot_id = f.last_seen_snapshot_id AND o.project_dir = :dir)
                        ORDER BY f.package_name, f.version, f.canonical_advisory_id""")
                .param("repo", repoId).param("dir", project.dir()).param("eco", project.ecosystem())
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
