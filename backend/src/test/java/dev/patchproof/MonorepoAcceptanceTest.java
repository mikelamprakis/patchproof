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
 * One repository with a Java backend, an npm frontend and a Python mailer: all of them are inventoried, patched and
 * built on their own, and share one pull request. Uses the real Maven, npm and uv against their real registries.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("mock")
@Testcontainers
class MonorepoAcceptanceTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    static final Path TMP;
    static final Path GIT_ROOT;
    static final Path SAMPLES = Path.of("src/test/fixtures/sample-repos").toAbsolutePath().normalize();

    static {
        try {
            TMP = Files.createTempDirectory("patchproof-mono-");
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
    static void requireTools() {
        for (String tool : List.of("mvn", "npm", "uv")) Assumptions.assumeTrue(commandWorks(tool, "--version"), tool + " is not on PATH");
    }

    private static final String REPO = "shop";

    @Test
    void oneRepositoryWithSeveralProjectsGetsOnePullRequest() throws Exception {
        when(mail.createMimeMessage()).thenAnswer(i -> new MimeMessage((Session) null));
        mockOsv.useScenario("day2");
        mockOsv.setOutage(false);
        Path src = TMP.resolve("src");
        copy(SAMPLES.resolve("billing-service"), Files.createDirectories(src).resolve("backend"));
        copy(SAMPLES.resolve("web-catalog"), src.resolve("frontend"));
        copy(SAMPLES.resolve("invoice-mailer"), src.resolve("mailer"));
        copy(SAMPLES.resolve("rates-api"), Files.createDirectories(src.resolve("examples")).resolve("rates"));
        Files.writeString(Files.createDirectories(src.resolve("docs-site")).resolve("package.json"), "{\"name\":\"docs\"}");
        Path bare = GIT_ROOT.resolve("demo/" + REPO + ".git");
        Files.createDirectories(bare.getParent());
        run(TMP, "git", "init", "-q", "--bare", "-b", "main", bare.toString());
        run(src, "git", "init", "-q", "-b", "main");
        run(src, "git", "remote", "add", "origin", bare.toString());
        var registered = repositories.register("demo/" + REPO, "main", "file://" + bare, null);
        long id = registered.repository().id();

        // Every project is found. The example is left alone until someone asks for it, and what cannot be covered is named.
        String first = commit(src, "init");
        announce(registered.ingestToken(), first);
        worker.drain();
        JsonNode repo = repository(id);
        assertThat(repo.get("inventoryStatus").asString()).as(repo.toString()).isEqualTo("OK");
        assertThat(repo.get("inventoryNote").asString()).contains("Not covered: In docs-site/: package.json has no package-lock.json");
        assertThat(projects(repo)).containsExactly("backend Maven true OK", "frontend npm true OK", "mailer PyPI true OK", "examples/rates PyPI false null");

        // The mailer's upgrade breaks its tests: one draft with all upgrades, which says which project failed.
        long run = startRun(List.of(id));
        drainUntilFinished(run);
        JsonNode a = attempts(run).get("demo/" + REPO);
        assertThat(a.get("outcome").asString()).as(a.toString()).isEqualTo("PR_DRAFT");
        assertThat(files(a)).containsExactlyInAnyOrder("backend/pom.xml", "frontend/package.json", "mailer/requirements.txt");
        assertThat(builds(a)).containsExactly("backend Maven PASSED", "frontend npm PASSED", "mailer PyPI FAILED");
        assertThat(a.at("/build/failedStage").asString()).isEqualTo("test");
        assertThat(a.at("/verification/introducedFindings")).isEmpty();
        String body = pull().get("body").asString();
        assertThat(body).contains("the build of mailer/ (PyPI) failed at test", "| backend/ (Maven) |", "| frontend/ (npm) |", "in `frontend/package.json`")
                .doesNotContain("examples/");
        assertThat(report(run, "failures")).contains("Failed project: `mailer/` (PyPI)", "cannot import name 'Markup'");

        // AI repair works inside the one broken project.
        mvc.perform(put("/api/repositories/" + id + "/ai-repair").with(user("operator")).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true}")).andExpect(status().isOk());
        run = startRun(List.of(id));
        drainUntilFinished(run);
        a = attempts(run).get("demo/" + REPO);
        assertThat(a.get("outcome").asString()).as(a.toString()).isEqualTo("PR_READY");
        assertThat(a.at("/repair/changedFiles/0").asString()).isEqualTo("mailer/mailer/invoice.py");
        assertThat(show("mailer/mailer/invoice.py")).contains("from markupsafe import Markup");
        assertThat(builds(a)).containsExactly("backend Maven PASSED", "frontend npm PASSED", "mailer PyPI PASSED");

        // Switching the mailer off and the example on: new findings there are onboarding, nobody introduced them.
        settings(id, List.of(Map.of("dir", "mailer", "ecosystem", "PyPI", "enabled", false),
                Map.of("dir", "examples/rates", "ecosystem", "PyPI", "enabled", true)));
        worker.drain();
        assertThat(projects(repository(id))).containsExactly("backend Maven true OK", "frontend npm true OK", "mailer PyPI false OK", "examples/rates PyPI true OK");
        run = startRun(List.of(id));
        drainUntilFinished(run);
        a = attempts(run).get("demo/" + REPO);
        assertThat(a.get("outcome").asString()).as(a.toString()).isEqualTo("PR_READY");
        assertThat(files(a)).contains("backend/pom.xml", "frontend/package.json", "examples/rates/pyproject.toml").doesNotContain("mailer/requirements.txt");
        assertThat(jdbc.sql("SELECT DISTINCT origin FROM finding WHERE package_name = 'idna'").query(String.class).list()).containsExactly("ONBOARDING");
        assertThat(jdbc.sql("""
                SELECT DISTINCT e.detail ->> 'reason' FROM finding f JOIN finding_event e ON e.finding_id = f.id AND e.type = 'RESOLVED'
                WHERE f.package_name = 'jinja2' AND f.version = '3.0.3'""").query(String.class).list()).containsExactly("its project is no longer covered");
        assertThat(json.readTree(GIT_ROOT.resolve("mock-github.json").toFile()).get("pulls")).hasSize(1);

        // A lockfile that cannot be read keeps that project's findings and does not stop the others.
        String lock = Files.readString(src.resolve("frontend/package-lock.json"));
        Files.writeString(src.resolve("frontend/package-lock.json"), "<<<<<<< HEAD");
        String second = commit(src, "bad merge");
        announce(registered.ingestToken(), second);
        worker.drain();
        repo = repository(id);
        assertThat(repo.get("inventoryStatus").asString()).as(repo.toString()).isEqualTo("PARTIAL");
        assertThat(repo.get("commitSha").asString()).isEqualTo(second);
        assertThat(repo.get("inventoryNote").asString()).contains("In frontend/: ", "from commit " + first.substring(0, 12) + " are kept");
        run = startRun(List.of(id));
        drainUntilFinished(run);
        assertThat(openFindings("lodash")).isEqualTo(4);
        assertThat(runField(run, "status")).isEqualTo("COMPLETED");
        a = attempts(run).get("demo/" + REPO);
        assertThat(files(a)).as(a.toString()).contains("backend/pom.xml").doesNotContain("frontend/package.json");
        assertThat(a.at("/plan/blockers").toString()).contains("In frontend/ (npm): ", "lodash");

        // CI can keep uploading the Maven tree. It says nothing about the frontend, which is read next.
        Files.writeString(src.resolve("frontend/package-lock.json"), lock);
        String third = commit(src, "fix lockfile");
        uploadMavenTree(registered.ingestToken(), src.resolve("backend"), third);
        assertThat(openPackages(id, "frontend")).isPositive();
        worker.drain();
        repo = repository(id);
        assertThat(repo.get("inventoryStatus").asString()).isEqualTo("OK");
        assertThat(repo.get("commitSha").asString()).isEqualTo(third);

        mvc.perform(put("/api/repositories/" + id + "/projects").with(user("operator")).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("projects", List.of(Map.of("dir", "nowhere", "ecosystem", "npm", "enabled", true))))))
                .andExpect(status().isBadRequest());
    }

    // --- helpers -----------------------------------------------------------------------------------------------

    private String commit(Path src, String message) throws Exception {
        run(src, "git", "add", "-A");
        run(src, "git", "-c", "user.name=Dev", "-c", "user.email=dev@example.invalid", "commit", "-q", "-m", message);
        run(src, "git", "push", "-q", "origin", "main");
        return run(src, "git", "rev-parse", "HEAD").strip();
    }

    private void announce(String token, String sha) throws Exception {
        mvc.perform(post("/api/ingest/commit").header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("repository", "demo/" + REPO, "commitSha", sha)))).andExpect(status().isAccepted());
    }

    private void uploadMavenTree(String token, Path project, String sha) throws Exception {
        run(project, "mvn", "-B", "-q", "org.apache.maven.plugins:maven-dependency-plugin:3.7.0:tree",
                "-DoutputType=json", "-DoutputFile=target/patchproof-dependency-tree.json");
        mvc.perform(post("/api/ingest/maven-tree").header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("repository", "demo/" + REPO, "commitSha", sha, "ref", "refs/heads/main",
                        "modules", List.of(json.readTree(project.resolve("target/patchproof-dependency-tree.json").toFile()))))))
                .andExpect(status().isCreated());
    }

    private void settings(long id, List<Map<String, Object>> projects) throws Exception {
        mvc.perform(put("/api/repositories/" + id + "/projects").with(user("operator")).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("projects", projects)))).andExpect(status().isOk());
    }

    private JsonNode repository(long id) throws Exception {
        return json.readTree(mvc.perform(get("/api/repositories/" + id).with(user("operator"))).andReturn().getResponse().getContentAsString());
    }

    private static List<String> projects(JsonNode repo) {
        List<String> out = new ArrayList<>();
        repo.get("projects").forEach(p -> out.add(p.get("dir").asString() + " " + p.get("ecosystem").asString() + " " + p.get("enabled").asBoolean()
                + " " + (p.get("status").isNull() ? "null" : p.get("status").asString())));
        return out;
    }

    private static List<String> builds(JsonNode attempt) {
        List<String> out = new ArrayList<>();
        attempt.at("/build/projects").forEach(p -> out.add(p.get("dir").asString() + " " + p.get("ecosystem").asString() + " "
                + p.at("/build/status").asString()));
        return out;
    }

    private static java.util.Set<String> files(JsonNode attempt) {
        java.util.Set<String> out = new java.util.TreeSet<>();
        attempt.at("/plan/changes").forEach(c -> out.add(c.get("file").asString()));
        return out;
    }

    private JsonNode pull() {
        return json.readTree(GIT_ROOT.resolve("mock-github.json").toFile()).get("pulls").get(0);
    }

    private int openFindings(String name) {
        return jdbc.sql("SELECT count(*) FROM finding WHERE status = 'OPEN' AND package_name = :n").param("n", name).query(Integer.class).single();
    }

    private int openPackages(long id, String dir) {
        return jdbc.sql("""
                SELECT count(*) FROM repository r JOIN snapshot_module m ON m.snapshot_id = r.current_snapshot_id
                JOIN snapshot_package p ON p.module_id = m.id WHERE r.id = :id AND m.project_dir = :dir""")
                .param("id", id).param("dir", dir).query(Integer.class).single();
    }

    private String show(String file) throws Exception {
        return run(TMP, "git", "--git-dir", GIT_ROOT.resolve("demo/" + REPO + ".git").toString(), "show", "patchproof/security-upgrades:" + file);
    }

    private void drainUntilFinished(long id) {
        for (int i = 0; i < 20 && List.of("QUEUED", "RUNNING").contains(runField(id, "status")); i++) worker.drain();
        assertThat(runField(id, "status")).isNotIn("QUEUED", "RUNNING");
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
