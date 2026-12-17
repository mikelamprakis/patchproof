package dev.patchproof;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.patchproof.mock.MockOsvServer;
import dev.patchproof.jobs.JobHandler;
import dev.patchproof.jobs.JobQueue;
import dev.patchproof.jobs.JobWorker;
import dev.patchproof.repository.RepositoryService;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Milestone 5: one run over Java, npm and Python repositories. One of them cannot be cloned, one is broken by its
 * upgrade, and the server "dies" in the middle of a third; every other repository still gets its result, and the
 * interrupted one is finished after the restart without a second branch or pull request. Uses the real Maven, npm
 * and uv against their real registries.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("mock")
@Testcontainers
class MixedRunAcceptanceTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    static final Path TMP;
    static final Path GIT_ROOT;
    static final Path SAMPLES = Path.of("src/test/fixtures/sample-repos").toAbsolutePath().normalize();

    static {
        try {
            TMP = Files.createTempDirectory("patchproof-m5-");
            GIT_ROOT = TMP.resolve("git");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        int port;
        try (var socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        registry.add("server.port", () -> port);
        registry.add("patchproof.osv.base-url", () -> "http://localhost:" + port + "/mock-osv");
        registry.add("patchproof.github.api-url", () -> "http://localhost:" + port + "/mock-github/api");
        registry.add("patchproof.github.web-url", () -> "http://localhost:" + port + "/mock-github");
        registry.add("patchproof.mock.github.git-root", GIT_ROOT::toString);
        registry.add("patchproof.work-dir", () -> TMP.resolve("work").toString());
        registry.add("patchproof.runner.mode", () -> "local");
        registry.add("patchproof.jobs.worker-enabled", () -> "false");
        registry.add("patchproof.github.app.id", () -> "");
        registry.add("patchproof.data-dir", () -> System.getProperty("java.io.tmpdir") + "/patchproof-test-no-data");
        registry.add("patchproof.jobs.retry-base-delay", () -> "0s");
        registry.add("patchproof.triggers.enabled", () -> "false");
        registry.add("patchproof.repair.provider", () -> "recorded");
        registry.add("patchproof.repair.recorded-file", () -> "src/test/fixtures/repair/recorded.json");
    }

    @MockitoBean JavaMailSender mail;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired RepositoryService repositories;
    @Autowired JobWorker worker;
    @Autowired JobQueue queue;
    @Autowired List<JobHandler> handlers;
    @Autowired MockOsvServer mockOsv;
    @Autowired JdbcClient jdbc;

    @BeforeAll
    static void requireTools() {
        for (String tool : List.of("mvn", "npm", "uv")) Assumptions.assumeTrue(commandWorks(tool, "--version"), tool + " is not on PATH");
    }

    @Test
    void mixedRunFinishesEveryRepositoryAndSurvivesARestart() throws Exception {
        when(mail.createMimeMessage()).thenAnswer(i -> new MimeMessage((Session) null));
        mockOsv.useScenario("day2");
        mockOsv.setOutage(false);
        long billing = onboard("billing-service");
        long catalog = onboardByCommit("web-catalog");
        long rates = onboardByCommit("rates-api");
        long invoices = onboardByCommit("invoice-mailer");
        worker.drain();

        JsonNode repos = json.readTree(mvc.perform(get("/api/repositories").with(user("operator"))).andReturn().getResponse().getContentAsString());
        Map<String, String> ecosystems = new LinkedHashMap<>();
        repos.forEach(r -> ecosystems.put(r.get("fullName").asString(), r.get("ecosystem").asString()));
        assertThat(ecosystems).containsEntry("demo/billing-service", "Maven").containsEntry("demo/web-catalog", "npm")
                .containsEntry("demo/rates-api", "PyPI").containsEntry("demo/invoice-mailer", "PyPI");

        // invoice-mailer disappears after its inventory was taken.
        Path gone = GIT_ROOT.resolve("demo/invoice-mailer.git");
        Path parked = TMP.resolve("parked.git");
        Files.move(gone, parked);

        long run = startRun(List.of(billing, catalog, rates, invoices));
        // The scan, then one repository after the other; stop once two are done and a third has been claimed.
        while (count(run, "status = 'DONE'") < 2) runOne();
        var dead = queue.claim("server-that-dies").orElseThrow();
        long interrupted = json.readTree(dead.payload()).get("attemptId").asLong();
        jdbc.sql("UPDATE remediation_attempt SET status = 'BUILDING', attempts = 1, started_at = now() WHERE id = :id").param("id", interrupted).update();
        Path leftover = Files.createDirectories(TMP.resolve("work/attempts/" + interrupted + "/repo/half-done"));
        Files.writeString(leftover.resolve("file"), "from before the restart");
        assertThat(runField(run, "status")).isEqualTo("RUNNING");

        // Nobody else may take the job while its lease is valid; after the restart it expires.
        worker.drain();
        assertThat(attemptStatus(interrupted)).isEqualTo("BUILDING");
        assertThat(runField(run, "status")).isEqualTo("RUNNING");
        jdbc.sql("UPDATE job SET lease_expires_at = now() - interval '1 second' WHERE id = :id").param("id", dead.id()).update();
        drainUntilFinished(run);

        Map<String, JsonNode> attempts = attempts(run);
        assertThat(attemptStatus(interrupted)).isEqualTo("DONE");
        assertThat(attempts).hasSize(4);
        for (String name : List.of("billing-service", "web-catalog", "rates-api")) {
            JsonNode a = attempts.get("demo/" + name);
            assertThat(a.get("outcome").asString()).as(name + ": " + a).isEqualTo("PR_READY");
            assertThat(a.get("prHeadSha").asString()).isEqualTo(branchHead(name));
            assertThat(a.at("/verification/introduced")).isEmpty();
        }
        assertThat(attempts.get("demo/invoice-mailer").get("outcome").asString()).isEqualTo("FAILED");

        assertThat(changes(attempts.get("demo/web-catalog"))).containsExactlyInAnyOrder("lodash 4.17.20 4.18.0 MANIFEST", "minimist 0.0.8 0.2.4 OVERRIDE");
        assertThat(changes(attempts.get("demo/rates-api"))).containsExactlyInAnyOrder("jinja2 3.1.2 3.1.6 MANIFEST", "idna 3.6 3.15 LOCKFILE");
        assertThat(show("web-catalog", "package-lock.json")).contains("minimist-0.2.4.tgz", "lodash-4.18.0.tgz").doesNotContain("lodash-4.17.20.tgz");
        assertThat(show("rates-api", "pyproject.toml")).contains("\"jinja2==3.1.6\"");
        assertThat(attempts.get("demo/web-catalog").at("/build/command").asString()).isEqualTo("npm ci --no-audit --no-fund && npm test");

        // One pull request each, also for the repository that was started twice.
        JsonNode pulls = json.readTree(GIT_ROOT.resolve("mock-github.json").toFile()).get("pulls");
        assertThat(pulls).hasSize(3);
        assertThat(report(run, "summary")).contains("demo/billing-service", "demo/web-catalog", "demo/rates-api", "demo/invoice-mailer", "4.18.0");

        // A later run with the repository back: its upgrade breaks the tests, which leaves a draft and a failure report.
        Files.move(parked, gone);
        long second = startRun(List.of(invoices));
        drainUntilFinished(second);
        JsonNode draft = attempts(second).get("demo/invoice-mailer");
        assertThat(draft.get("outcome").asString()).isEqualTo("PR_DRAFT");
        assertThat(draft.at("/build/failedStage").asString()).isEqualTo("test");
        assertThat(draft.at("/build/errorExcerpt").toString()).contains("cannot import name 'Markup' from 'jinja2'");
        assertThat(report(second, "failures")).contains("demo/invoice-mailer", "Markup");

        // With AI repair on, the recorded answer fixes the import.
        mvc.perform(put("/api/repositories/" + invoices + "/ai-repair").with(user("operator")).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true}")).andExpect(status().isOk());
        long third = startRun(List.of(invoices));
        drainUntilFinished(third);
        JsonNode repaired = attempts(third).get("demo/invoice-mailer");
        assertThat(repaired.get("outcome").asString()).as(repaired.toString()).isEqualTo("PR_READY");
        assertThat(show("invoice-mailer", "mailer/invoice.py")).contains("from markupsafe import Markup");
    }

    // --- helpers -----------------------------------------------------------------------------------------------

    /** Creates a bare repository from a sample, registers it and announces the commit, as CI of any ecosystem can. */
    private long onboardByCommit(String name) throws Exception {
        Path src = TMP.resolve("src-" + name);
        String sha = push(name, src);
        var registered = repositories.register("demo/" + name, "main", "file://" + GIT_ROOT.resolve("demo/" + name + ".git"), null);
        String body = json.writeValueAsString(Map.of("repository", "demo/" + name, "commitSha", sha));
        mvc.perform(post("/api/ingest/commit").header("Authorization", "Bearer wrong").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/ingest/commit").header("Authorization", "Bearer " + registered.ingestToken())
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isAccepted());
        return registered.repository().id();
    }

    private String push(String name, Path src) throws Exception {
        copy(SAMPLES.resolve(name), src);
        Path bare = GIT_ROOT.resolve("demo").resolve(name + ".git");
        Files.createDirectories(bare.getParent());
        run(src, "git", "init", "-q", "-b", "main");
        run(src, "git", "add", "-A");
        run(src, "git", "-c", "user.name=Dev", "-c", "user.email=dev@example.invalid", "commit", "-q", "-m", "init");
        run(TMP, "git", "init", "-q", "--bare", "-b", "main", bare.toString());
        run(src, "git", "push", "-q", bare.toString(), "main");
        return run(src, "git", "rev-parse", "HEAD").strip();
    }

    /** Runs a single job, as a server does that is stopped right afterwards. */
    private void runOne() throws Exception {
        var job = queue.claim("server-that-dies").orElseThrow();
        var handler = handlers.stream().filter(h -> h.type().equals(job.type())).findFirst().orElseThrow();
        try {
            handler.handle(job, () -> {});
            queue.complete(job);
        } catch (Exception e) {
            if (queue.fail(job, e.toString())) handler.onPermanentFailure(job, e);
        }
    }

    private int count(long run, String where) {
        return jdbc.sql("SELECT count(*) FROM remediation_attempt WHERE scan_run_id = :r AND " + where).param("r", run).query(Integer.class).single();
    }

    private String attemptStatus(long id) {
        return jdbc.sql("SELECT status FROM remediation_attempt WHERE id = :id").param("id", id).query(String.class).single();
    }

    private static List<String> changes(JsonNode attempt) {
        List<String> out = new ArrayList<>();
        attempt.at("/plan/changes").forEach(c -> out.add(c.get("packageName").asString() + " " + c.get("fromVersion").asString() + " "
                + c.get("toVersion").asString() + " " + c.get("strategy").asString()));
        return out;
    }

    private String show(String name, String file) throws Exception {
        return run(TMP, "git", "--git-dir", GIT_ROOT.resolve("demo/" + name + ".git").toString(), "show", "patchproof/security-upgrades:" + file);
    }

    private void drainUntilFinished(long id) {
        for (int i = 0; i < 20 && List.of("QUEUED", "RUNNING").contains(runField(id, "status")); i++) worker.drain();
        assertThat(runField(id, "status")).isNotIn("QUEUED", "RUNNING");
    }

    /** Creates a bare repository from a sample, uploads its resolved tree for that commit, registers it. */
    private long onboard(String name) throws Exception {
        Path src = TMP.resolve("src-" + name);
        Path bare = GIT_ROOT.resolve("demo").resolve(name + ".git");
        String sha = push(name, src);

        run(src, "mvn", "-B", "-q", "org.apache.maven.plugins:maven-dependency-plugin:3.7.0:tree",
                "-DoutputType=json", "-DoutputFile=target/patchproof-dependency-tree.json");
        List<JsonNode> modules = new ArrayList<>();
        try (Stream<Path> files = Files.walk(src)) {
            for (Path p : files.filter(f -> f.endsWith("target/patchproof-dependency-tree.json")).sorted().toList()) {
                modules.add(json.readTree(p.toFile()));
            }
        }
        var registered = repositories.register("demo/" + name, "main", "file://" + bare, null);
        String body = json.writeValueAsString(Map.of("repository", "demo/" + name, "commitSha", sha,
                "ref", "refs/heads/main", "modules", modules));
        mvc.perform(post("/api/ingest/maven-tree").header("Authorization", "Bearer " + registered.ingestToken())
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isCreated());
        return registered.repository().id();
    }

    private long startRun(java.util.Collection<Long> repoIds) throws Exception {
        String response = mvc.perform(post("/api/scans").with(user("operator")).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("repositoryIds", repoIds, "remediate", true))))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        return json.readTree(response).get("id").asLong();
    }

    private String runField(long id, String column) {
        return jdbc.sql("SELECT " + column + " FROM scan_run WHERE id = :id").param("id", id).query(String.class).single();
    }

    private Map<String, JsonNode> attempts(long runId) throws Exception {
        JsonNode list = json.readTree(mvc.perform(get("/api/scans/" + runId + "/attempts").with(user("operator")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        Map<String, JsonNode> byRepo = new LinkedHashMap<>();
        list.forEach(a -> byRepo.put(a.get("repository").asString(), a));
        return byRepo;
    }

    private String report(long runId, String kind) throws Exception {
        return json.readTree(mvc.perform(get("/api/scans/" + runId + "/reports/" + kind).with(user("operator")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("markdown").asString();
    }

    private String branchHead(String name) throws Exception {
        var p = new ProcessBuilder("git", "--git-dir", GIT_ROOT.resolve("demo/" + name + ".git").toString(),
                "rev-parse", "--verify", "--quiet", "refs/heads/patchproof/security-upgrades").start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        return p.waitFor() == 0 ? out : null;
    }

    private static String run(Path dir, String... command) throws Exception {
        Process p = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!p.waitFor(10, TimeUnit.MINUTES) || p.exitValue() != 0) {
            throw new IllegalStateException(String.join(" ", command) + " failed:\n" + out);
        }
        return out;
    }

    private static boolean commandWorks(String... command) {
        try {
            Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static void copy(Path from, Path to) throws IOException {
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path p : walk.sorted(Comparator.naturalOrder()).toList()) {
                Path rel = from.relativize(p);
                if (rel.toString().equals("target") || rel.toString().contains("target/") || rel.toString().endsWith("/target")) continue;
                Path dest = to.resolve(rel.toString());
                if (Files.isDirectory(p)) Files.createDirectories(dest);
                else Files.copy(p, dest);
            }
        }
    }
}
