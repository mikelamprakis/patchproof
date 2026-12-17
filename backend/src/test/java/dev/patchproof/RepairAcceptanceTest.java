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
 * Milestone 4, part 1: a small compatibility repair. The SnakeYAML 2.0 upgrade of orders-service breaks compilation
 * (Constructor(Class) was removed). With AI repair on for the repository, the recorded model answer edits the
 * source, PatchProof reruns the original build, commits the repair on top of the upgrade, and opens a
 * ready-for-review PR whose body and reports show the repair. Uses the real Maven build, as milestone 2 does.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("mock")
@Testcontainers
class RepairAcceptanceTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    static final Path TMP;
    static final Path GIT_ROOT;
    static final Path SAMPLES = Path.of("src/test/fixtures/sample-repos").toAbsolutePath().normalize();

    static {
        try {
            TMP = Files.createTempDirectory("patchproof-m4-");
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
    @Autowired MockOsvServer mockOsv;
    @Autowired JdbcClient jdbc;

    @BeforeAll
    static void requireMaven() {
        Assumptions.assumeTrue(commandWorks("mvn", "-v"), "mvn is not on PATH");
    }

    @Test
    void repairsACompileBreakAndOpensAReadyPrWithTheRepairShown() throws Exception {
        when(mail.createMimeMessage()).thenAnswer(i -> new MimeMessage((Session) null));
        mockOsv.useScenario("day2");
        mockOsv.setOutage(false);
        long repo = onboard("orders-service");
        mvc.perform(put("/api/repositories/" + repo + "/settings").with(user("operator")).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                                "cloneUrl", "file://" + GIT_ROOT.resolve("demo/orders-service.git"), "aiRepair", true))))
                .andExpect(status().isOk());

        long run = runWithRemediation(List.of(repo));
        JsonNode orders = attempts(run).get("demo/orders-service");

        assertThat(orders.get("outcome").asString()).isEqualTo("PR_READY");
        assertThat(orders.get("prDraft").asBoolean()).isFalse();
        assertThat(orders.at("/build/status").asString()).isEqualTo("PASSED");
        assertThat(orders.at("/build/artifacts/0/sha256").asString()).hasSize(64);
        JsonNode repair = orders.get("repair");
        assertThat(repair.get("status").asString()).isEqualTo("REPAIRED");
        assertThat(repair.get("provider").asString()).contains("recorded");
        assertThat(repair.at("/attempts/0/buildStatus").asString()).isEqualTo("PASSED");
        assertThat(repair.at("/attempts/0/edits")).hasSize(2)
                .allSatisfy(e -> assertThat(e.get("status").asString()).isEqualTo("APPLIED"));
        assertThat(repair.at("/changedFiles/0").asString()).isEqualTo("orders-api/src/main/java/demo/orders/RoutingRules.java");
        assertThat(repair.get("diff").asString()).contains("+import org.yaml.snakeyaml.LoaderOptions;",
                "new Constructor(Rule.class, new LoaderOptions())");

        // The candidate is the repair commit on top of the upgrade commit; the PR and its status point at it.
        String head = orders.get("patchCommit").asString();
        assertThat(repair.get("commit").asString()).isEqualTo(head);
        assertThat(orders.get("prHeadSha").asString()).isEqualTo(head);
        assertThat(branchHead("orders-service")).isEqualTo(head);
        String bare = GIT_ROOT.resolve("demo/orders-service.git").toString();
        assertThat(run(TMP, "git", "--git-dir", bare, "log", "--format=%s", "main.." + head))
                .contains("Adapt code to the upgraded dependencies", "Security: upgrade");
        assertThat(run(TMP, "git", "--git-dir", bare, "show", head + ":orders-api/src/main/java/demo/orders/RoutingRules.java"))
                .contains("new LoaderOptions()");
        JsonNode state = json.readTree(GIT_ROOT.resolve("mock-github.json").toFile());
        state.get("statuses").forEach(s -> {
            if (s.get("sha").asString().equals(head)) assertThat(s.get("state").asString()).isEqualTo("success");
        });
        assertThat(state.at("/pulls/0/body").asString()).contains("Status: ready for review",
                "after an automated compatibility repair", "Automated compatibility repair: the build passes",
                "LoaderOptions", "recorded answers");
        assertThat(state.at("/pulls/0/draft").asBoolean()).isFalse();

        // Reports show the repair; nothing failed, so there is no failure report.
        assertThat(report(run, "summary")).contains("Automated repair:", "repaired, build passes");
        mvc.perform(get("/api/scans/" + run + "/reports/failures").with(user("operator"))).andExpect(status().isNotFound());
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
