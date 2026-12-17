package dev.patchproof;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.patchproof.mock.MockOsvServer;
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
import org.mockito.ArgumentCaptor;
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
 * Milestone 2 acceptance: a manual run over three repositories verifies an upgrade, builds it, opens a PR, writes
 * both reports and sends the operator email, and also demonstrates a missing fix and a build failure:
 *
 * <ul>
 *   <li>billing-service: commons-text property bump, build and tests pass → ready-for-review PR, success status</li>
 *   <li>orders-service: transitive SnakeYAML 2.0 pin breaks compilation → draft PR, failure status, failure report</li>
 *   <li>legacy-service: jackson-mapper-asl has no fixed release → blocker, no PR</li>
 * </ul>
 *
 * A second run must update the same PRs instead of opening new ones.
 *
 * <p>Uses real bare git repositories, the mock GitHub over HTTP, and Maven on this machine ("local" runner).
 * Needs `mvn` on PATH and access to Maven Central; skipped otherwise.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("mock")
@Testcontainers
class RemediationAcceptanceTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    static final Path TMP;
    static final Path GIT_ROOT;
    static final Path SAMPLES = Path.of("src/test/fixtures/sample-repos").toAbsolutePath().normalize();

    static {
        try {
            TMP = Files.createTempDirectory("patchproof-m2-");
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
        registry.add("patchproof.github.app.id", () -> "");   // no GitHub App sync in this test
        registry.add("patchproof.data-dir", () -> System.getProperty("java.io.tmpdir") + "/patchproof-test-no-data");
        registry.add("patchproof.jobs.retry-base-delay", () -> "0s");
    }

    @MockitoBean JavaMailSender mail;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired RepositoryService repositories;
    @Autowired JobWorker worker;
    @Autowired MockOsvServer mockOsv;
    @Autowired JdbcClient jdbc;

    @BeforeAll
    static void requireMaven() {
        Assumptions.assumeTrue(commandWorks("mvn", "-v"), "mvn is not on PATH");
    }

    @Test
    void manualRunOpensReadyAndDraftPrsReportsABlockerAndEmailsOperators() throws Exception {
        when(mail.createMimeMessage()).thenAnswer(i -> new MimeMessage((Session) null));
        mockOsv.useScenario("day2");
        mockOsv.setOutage(false);

        Map<String, Long> ids = new LinkedHashMap<>();
        for (String name : List.of("billing-service", "legacy-service", "orders-service")) {
            ids.put(name, onboard(name));
        }

        long run1 = runWithRemediation(ids.values());
        assertThat(runField(run1, "status")).isEqualTo("COMPLETED");

        Map<String, JsonNode> attempts = attempts(run1);
        JsonNode billing = attempts.get("demo/billing-service");
        JsonNode orders = attempts.get("demo/orders-service");
        JsonNode legacy = attempts.get("demo/legacy-service");

        // Verified, built, ready-for-review PR.
        assertThat(billing.get("outcome").asString()).isEqualTo("PR_READY");
        assertThat(billing.at("/plan/changes/0/toVersion").asString()).isEqualTo("1.10.0");
        assertThat(billing.at("/plan/changes/0/strategy").asString()).isEqualTo("VERSION_PROPERTY");
        assertThat(billing.at("/verification/targetedCleared").asBoolean()).isTrue();
        assertThat(billing.at("/build/status").asString()).isEqualTo("PASSED");
        assertThat(billing.at("/build/artifacts/0/sha256").asString()).hasSize(64);
        assertThat(billing.get("prDraft").asBoolean()).isFalse();
        assertThat(billing.get("prHeadSha").asString()).isEqualTo(billing.get("patchCommit").asString());
        assertThat(branchHead("billing-service")).isEqualTo(billing.get("patchCommit").asString());

        // Build failure: draft PR with the failing stage recorded.
        assertThat(orders.get("outcome").asString()).isEqualTo("PR_DRAFT");
        assertThat(orders.get("prDraft").asBoolean()).isTrue();
        assertThat(orders.at("/build/status").asString()).isEqualTo("FAILED");
        assertThat(orders.at("/build/failedStage").asString()).isEqualTo("compile");
        assertThat(orders.at("/verification/targetedCleared").asBoolean()).isTrue();
        List<String> pinned = new ArrayList<>();
        orders.at("/plan/changes").forEach(c -> pinned.add(c.get("packageName").asString() + "@"
                + c.get("toVersion").asString() + ":" + c.get("strategy").asString()));
        assertThat(pinned).contains("org.yaml:snakeyaml@2.0:MANAGED_PIN");

        // Missing fix: blocker, no PR, no branch.
        assertThat(legacy.get("outcome").asString()).isEqualTo("BLOCKED");
        assertThat(legacy.get("prUrl").isNull()).isTrue();
        assertThat(legacy.at("/plan/blockers/0/packageName").asString()).isEqualTo("org.codehaus.jackson:jackson-mapper-asl");
        assertThat(branchHead("legacy-service")).isNull();

        // Commit statuses on the exact candidate SHAs.
        JsonNode state = json.readTree(GIT_ROOT.resolve("mock-github.json").toFile());
        assertThat(state.get("pulls")).hasSize(2);
        Map<String, String> statusBySha = new LinkedHashMap<>();
        state.get("statuses").forEach(s -> statusBySha.put(s.get("sha").asString(), s.get("state").asString()));
        assertThat(statusBySha.get(billing.get("patchCommit").asString())).isEqualTo("success");
        assertThat(statusBySha.get(orders.get("patchCommit").asString())).isEqualTo("failure");

        // Reports.
        String summary = report(run1, "summary");
        assertThat(summary).contains("demo/billing-service", "ready PR", "draft PR", "blocked",
                "GHSA-599f-7c49-w659", "CVE-2022-42889", "/mock-github/demo/billing-service/pull/");
        String failures = report(run1, "failures");
        assertThat(failures).contains("demo/orders-service", "build failure", "compile", "RoutingRules.java");
        assertThat(failures).doesNotContain("demo/billing-service");

        // One email per recipient, sent, without log content.
        List<Map<String, Object>> outbox = jdbc.sql("SELECT recipient, status, body_text FROM email_outbox WHERE scan_run_id = :r")
                .param("r", run1).query().listOfRows();
        assertThat(outbox).hasSize(2).allSatisfy(e -> {
            assertThat(e.get("status")).isEqualTo("SENT");
            assertThat((String) e.get("body_text")).contains("Failure report", "PR #", "jackson-mapper-asl")
                    .doesNotContain("[ERROR]", "RoutingRules");
        });
        ArgumentCaptor<MimeMessage> sent = ArgumentCaptor.forClass(MimeMessage.class);
        verify(mail, atLeastOnce()).send(sent.capture());
        assertThat(sent.getAllValues()).hasSize(2);
        assertThat(sent.getValue().getSubject()).isEqualTo("PatchProof run #" + run1 + ": 1 ready, 1 draft, 1 blocked, 1 with failures");

        // A second run reconciles with the open PRs instead of creating duplicates.
        long run2 = runWithRemediation(ids.values());
        Map<String, JsonNode> again = attempts(run2);
        assertThat(again.get("demo/billing-service").get("prNumber").asInt()).isEqualTo(billing.get("prNumber").asInt());
        assertThat(again.get("demo/orders-service").get("prNumber").asInt()).isEqualTo(orders.get("prNumber").asInt());
        assertThat(json.readTree(GIT_ROOT.resolve("mock-github.json").toFile()).get("pulls")).hasSize(2);
        assertThat(jdbc.sql("SELECT count(*) FROM pull_request").query(Integer.class).single()).isEqualTo(2);
        verify(mail, atLeastOnce()).send(any(MimeMessage.class));
    }

    // --- helpers -----------------------------------------------------------------------------------------------

    /** Creates a bare repository from a sample, uploads its resolved tree for that commit, registers it. */
    private long onboard(String name) throws Exception {
        Path src = TMP.resolve("src-" + name);
        copy(SAMPLES.resolve(name), src);
        Path bare = GIT_ROOT.resolve("demo").resolve(name + ".git");
        Files.createDirectories(bare.getParent());
        run(src, "git", "init", "-q", "-b", "main");
        run(src, "git", "add", "-A");
        run(src, "git", "-c", "user.name=Dev", "-c", "user.email=dev@example.invalid", "commit", "-q", "-m", "init");
        run(TMP, "git", "init", "-q", "--bare", "-b", "main", bare.toString());
        run(src, "git", "push", "-q", bare.toString(), "main");
        String sha = run(src, "git", "rev-parse", "HEAD").strip();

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

    private long runWithRemediation(java.util.Collection<Long> repoIds) throws Exception {
        String response = mvc.perform(post("/api/scans").with(user("operator")).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("repositoryIds", repoIds, "remediate", true))))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        long id = json.readTree(response).get("id").asLong();
        for (int i = 0; i < 20 && List.of("QUEUED", "RUNNING").contains(runField(id, "status")); i++) {
            worker.drain();
        }
        return id;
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
