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
 * Milestone 4, part 2: two sample Spring Boot services, where shop-orders asks shop-pricing for prices. Upgrading
 * commons-text passes every unit test of both. Together, the upgraded shop-pricing still works (ready PR, checked
 * against the exact jar digests), but the upgraded shop-orders can no longer read prices: draft PR, failed commit
 * status, failure report and email. Uses real Maven builds and real containers.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("mock")
@Testcontainers
class IntegrationAcceptanceTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    static final Path TMP;
    static final Path GIT_ROOT;
    static final Path SAMPLES = Path.of("src/test/fixtures/sample-repos").toAbsolutePath().normalize();

    static {
        try {
            TMP = Files.createTempDirectory("patchproof-m4b-");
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
        registry.add("patchproof.integration.ci-poll-interval", () -> "200ms");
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
    @Autowired MockOsvServer mockOsv;
    @Autowired JdbcClient jdbc;

    @BeforeAll
    static void requireMaven() {
        Assumptions.assumeTrue(commandWorks("mvn", "-v"), "mvn is not on PATH");
        Assumptions.assumeTrue(commandWorks("docker", "version"), "docker is not running");
        Assumptions.assumeTrue(commandWorks("python3", "--version"), "python3 is not on PATH");
    }

    @Test
    void anUpgradeThatPassesItsOwnTestsButBreaksAnotherServiceStaysADraft() throws Exception {
        List<MimeMessage> sent = new ArrayList<>();
        when(mail.createMimeMessage()).thenAnswer(i -> new MimeMessage((Session) null));
        org.mockito.Mockito.doAnswer(i -> sent.add(i.getArgument(0))).when(mail).send(org.mockito.ArgumentMatchers.any(MimeMessage.class));
        mockOsv.useScenario("day1");
        mockOsv.setOutage(false);
        long orders = onboard("shop-orders");
        long pricing = onboard("shop-pricing");

        // The services and the handshake, as the form sends them.
        JsonNode setup = call(post("/api/integration/setups"), 201, setup(orders, pricing, "19.98"));
        long setupId = setup.get("id").asLong();
        assertThat(setup.get("version").asInt()).isEqualTo(1);
        call(post("/api/integration/setups"), 400, setup(orders, 999_999, "19.98"));

        // Test now: the current versions work together.
        long testRun = call(post("/api/integration/setups/" + setupId + "/run"), 202, null).get("runId").asLong();
        mvc.perform(post("/api/integration/setups/" + setupId + "/run").with(user("operator")).with(csrf())).andExpect(status().isConflict());
        worker.drain();
        JsonNode now = call(get("/api/integration/setups/" + setupId + "/runs"), 200, null).get(0);
        assertThat(now.get("id").asLong()).isEqualTo(testRun);
        assertThat(now.at("/result/note").toString() + now.get("status").asString()).isEqualTo("nullPASSED");
        assertThat(now.at("/result/services")).hasSize(2).allSatisfy(x -> {
            assertThat(x.get("role").asString()).isEqualTo("CURRENT");
            assertThat(x.get("sha256").asString()).hasSize(64);
        });

        long run = runWithRemediation(List.of(orders, pricing));
        Map<String, JsonNode> attempts = attempts(run);

        // shop-pricing: the upgraded jar itself was tested, and the PR is ready.
        JsonNode good = attempts.get("demo/shop-pricing");
        assertThat(good.get("outcome").asString()).isEqualTo("PR_READY");
        JsonNode passed = good.at("/integration/0");
        assertThat(passed.get("status").asString()).isEqualTo("PASSED");
        JsonNode tested = service(passed, "pricing");
        assertThat(tested.get("role").asString()).isEqualTo("CANDIDATE");
        assertThat(tested.get("commit").asString()).isEqualTo(good.get("patchCommit").asString());
        assertThat(tested.get("sha256").asString()).isEqualTo(good.at("/build/artifacts/0/sha256").asString());
        assertThat(service(passed, "orders").get("role").asString()).isEqualTo("CURRENT");

        // shop-orders: its own build passes, the conversation does not.
        JsonNode bad = attempts.get("demo/shop-orders");
        assertThat(bad.at("/build/status").asString()).isEqualTo("PASSED");
        assertThat(bad.get("outcome").asString()).isEqualTo("PR_DRAFT");
        assertThat(bad.get("prDraft").asBoolean()).isTrue();
        JsonNode failed = bad.at("/integration/0");
        assertThat(failed.get("status").asString()).isEqualTo("FAILED");
        assertThat(failed.get("withoutUpgrade").asString()).isEqualTo("PASSED");
        assertThat(failed.get("note").asString()).contains("so the upgrade causes this failure");
        assertThat(failed.at("/checks/0/failures/0").asString()).isEqualTo("answered with status 502, expected 201");
        assertThat(service(failed, "orders").get("sha256").asString()).isEqualTo(bad.at("/build/artifacts/0/sha256").asString());

        JsonNode state = json.readTree(GIT_ROOT.resolve("mock-github.json").toFile());
        assertThat(commitStatus(state, good)).isEqualTo("success");
        assertThat(commitStatus(state, bad)).isEqualTo("failure");
        state.get("pulls").forEach(p -> {
            boolean draft = p.get("draft").asBoolean();
            assertThat(p.get("body").asString()).contains("### Integration tests", "Order gets a price",
                    draft ? "the required integration test" : "The integration tests with its other services passed");
        });

        assertThat(report(run, "failures")).contains("demo/shop-orders", "integration test failure", "Order gets a price")
                .doesNotContain("demo/shop-pricing |");
        assertThat(sent).isNotEmpty();
        assertThat(content(sent.getFirst())).contains("integration test failure at Shop checkout: Order gets a price")
                .doesNotContain("no usable price");

        // Warning only: the same failure no longer holds the PR back, but it is still reported.
        call(put("/api/integration/setups/" + setupId), 200, setup(orders, pricing, "19.98").replace("\"required\":true", "\"required\":false"));
        JsonNode warned = attempts(runWithRemediation(List.of(orders))).get("demo/shop-orders");
        assertThat(warned.get("outcome").asString()).isEqualTo("PR_READY");
        assertThat(warned.at("/integration/0/status").asString()).isEqualTo("FAILED");
        assertThat(warned.at("/integration/0/setupVersion").asInt()).isEqualTo(2);

        // The same setup in the team's own CI: the starter workflow, unchanged, gives the same verdicts.
        long e2e = e2eRepository();
        call(put("/api/integration/setups/" + setupId), 400, ciSetup(orders, pricing, e2e, "../evil.yml"));
        JsonNode moved = call(put("/api/integration/setups/" + setupId), 200, ciSetup(orders, pricing, e2e, ".github/workflows/patchproof-integration.yml"));
        assertThat(moved.get("environment").asString()).isEqualTo("CI");
        assertThat(moved.at("/config/ci/workflow").asString()).isEqualTo("patchproof-integration.yml");
        call(post("/api/integration/setups/" + setupId + "/run"), 202, null);
        worker.drain();
        JsonNode inCi = call(get("/api/integration/setups/" + setupId + "/runs"), 200, null).get(0);
        assertThat(inCi.at("/result/note").toString() + inCi.get("status").asString()).isEqualTo("nullPASSED");
        assertThat(inCi.get("ciUrl").asString()).contains("/demo/shop-e2e/actions/runs/");

        Map<String, JsonNode> viaCi = attempts(runWithRemediation(List.of(orders, pricing)));
        JsonNode goodCi = viaCi.get("demo/shop-pricing");
        assertThat(goodCi.get("outcome").asString()).isEqualTo("PR_READY");
        assertThat(service(goodCi.at("/integration/0"), "pricing").get("commit").asString()).isEqualTo(goodCi.get("patchCommit").asString());
        assertThat(service(goodCi.at("/integration/0"), "pricing").get("sha256").asString()).hasSize(64);
        JsonNode badCi = viaCi.get("demo/shop-orders");
        assertThat(badCi.get("outcome").asString()).isEqualTo("PR_DRAFT");
        assertThat(badCi.at("/integration/0/withoutUpgrade").asString()).isEqualTo("PASSED");
        assertThat(badCi.at("/integration/0/checks/0/failures/0").asString()).isEqualTo("answered with status 502, expected 201");
        assertThat(badCi.at("/integration/0/ci/conclusion").asString()).isEqualTo("success");
        JsonNode after = json.readTree(GIT_ROOT.resolve("mock-github.json").toFile());
        assertThat(commitStatus(after, goodCi)).isEqualTo("success");
        assertThat(commitStatus(after, badCi)).isEqualTo("failure");
        assertThat(after.get("pulls").toString()).contains("Ran in CI: workflow `patchproof-integration.yml` in demo/shop-e2e");

        // Nothing is left behind.
        String owner = java.util.HexFormat.of().toHexDigits(TMP.resolve("work").toAbsolutePath().normalize().toString().hashCode());
        assertThat(run(TMP, "docker", "ps", "-aq", "--filter", "label=patchproof.integration=" + owner)).isBlank();
        assertThat(run(TMP, "docker", "network", "ls", "-q", "--filter", "label=patchproof.integration=" + owner)).isBlank();
    }

    // --- helpers -----------------------------------------------------------------------------------------------

    private String setup(long orders, long pricing, String total) throws Exception {
        return json.writeValueAsString(Map.of("name", "Shop checkout", "required", true, "config", Map.of(
                "services", List.of(
                        Map.of("name", "orders", "repositoryId", orders, "port", 8080, "healthPath", "/health",
                                "env", Map.of("PRICING_URL", "http://pricing:8080")),
                        Map.of("name", "pricing", "repositoryId", pricing, "port", 8080, "healthPath", "/health")),
                "handshakes", List.of(Map.of("name", "Order gets a price", "service", "orders", "method", "POST", "path", "/orders",
                        "body", "{\"sku\":\"A1\",\"quantity\":2}", "expectedStatus", 201,
                        "expectations", List.of(Map.of("path", "total", "op", "EQUALS", "value", total)))))));
    }

    private String ciSetup(long orders, long pricing, long e2e, String workflow) throws Exception {
        return json.writeValueAsString(Map.of("name", "Shop checkout", "required", true, "config", Map.of(
                "ci", Map.of("repositoryId", e2e, "workflow", workflow),
                "services", List.of(Map.of("name", "orders", "repositoryId", orders), Map.of("name", "pricing", "repositoryId", pricing)),
                "handshakes", List.of(Map.of("name", "Order gets a price", "service", "orders", "method", "POST", "path", "/orders",
                        "body", "{\"sku\":\"A1\",\"quantity\":2}", "expectedStatus", 201,
                        "expectations", List.of(Map.of("path", "total", "op", "EQUALS", "value", "19.98")))))));
    }

    /** A repository that holds only the starter workflow and its helper, exactly as PatchProof offers them. */
    private long e2eRepository() throws Exception {
        Path src = TMP.resolve("src-shop-e2e");
        Path starter = Path.of("../frontend/public/ci").toAbsolutePath().normalize();
        Files.createDirectories(src.resolve(".github/workflows"));
        Files.copy(starter.resolve("patchproof-integration.yml"), src.resolve(".github/workflows/patchproof-integration.yml"));
        Files.copy(starter.resolve("patchproof.py"), src.resolve(".github/patchproof.py"));
        Path bare = GIT_ROOT.resolve("demo").resolve("shop-e2e.git");
        run(src, "git", "init", "-q", "-b", "main");
        run(src, "git", "add", "-A");
        run(src, "git", "-c", "user.name=Dev", "-c", "user.email=dev@example.invalid", "commit", "-q", "-m", "init");
        run(TMP, "git", "init", "-q", "--bare", "-b", "main", bare.toString());
        run(src, "git", "push", "-q", bare.toString(), "main");
        return call(post("/api/repositories"), 201, json.writeValueAsString(Map.of("fullName", "demo/shop-e2e", "defaultBranch", "main",
                "cloneUrl", bare.toUri().toString().replaceFirst("/$", "")))).at("/repository/id").asLong();
    }

    private JsonNode call(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request, int expected, String body) throws Exception {
        if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(body);
        String out = mvc.perform(request.with(user("operator")).with(csrf())).andExpect(status().is(expected))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return json.readTree(out);
    }

    private static JsonNode service(JsonNode result, String name) {
        for (JsonNode s : result.get("services")) if (s.get("name").asString().equals(name)) return s;
        throw new AssertionError("no service " + name);
    }

    private static String commitStatus(JsonNode state, JsonNode attempt) {
        String last = null;
        for (JsonNode s : state.get("statuses")) {
            if (s.get("sha").asString().equals(attempt.get("patchCommit").asString())) last = s.get("state").asString();
        }
        return last;
    }

    private static String content(MimeMessage m) throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        m.writeTo(out);
        return new String(out.toByteArray(), StandardCharsets.UTF_8).replace("=\r\n", "");
    }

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
