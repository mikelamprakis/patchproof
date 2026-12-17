package dev.patchproof;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.patchproof.mock.MockOsvServer;
import dev.patchproof.github.WebhookSignature;
import dev.patchproof.jobs.JobWorker;
import dev.patchproof.scm.GitHubTokenProvider;
import java.io.IOException;
import java.net.CookieManager;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * GitHub App connection, end to end against the mock GitHub over real HTTP:
 * install on selected repositories → signed webhook → sync → automatic inventory (Maven resolved, non-Maven marked
 * unsupported); repository-scoped installation tokens; push webhook → new snapshot; missed events reconciled by a
 * sync; deselecting and uninstalling disable repositories; webhook signature and redelivery handling; "Sign in
 * with GitHub" for an allowed and a refused user; an upgrade PR opened with the installation token.
 *
 * <p>Needs `mvn` on PATH and Maven Central access; skipped otherwise.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("mock")
@Testcontainers
class GitHubAppAcceptanceTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    static final Path TMP;
    static final Path GIT_ROOT;
    static final int PORT;
    static final Path SAMPLES = Path.of("src/test/fixtures/sample-repos").toAbsolutePath().normalize();

    static {
        try {
            TMP = Files.createTempDirectory("patchproof-app-");
            GIT_ROOT = TMP.resolve("git");
            try (var socket = new ServerSocket(0)) {
                PORT = socket.getLocalPort();
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        String base = "http://localhost:" + PORT;
        registry.add("server.port", () -> PORT);
        registry.add("patchproof.public-url", () -> base);
        registry.add("patchproof.osv.base-url", () -> base + "/mock-osv");
        registry.add("patchproof.github.api-url", () -> base + "/mock-github/api");
        registry.add("patchproof.github.web-url", () -> base + "/mock-github");
        registry.add("patchproof.github.token", () -> "");           // only installation tokens in this test
        registry.add("patchproof.github.app.private-key-path", () -> TMP.resolve("app.pem").toString());
        registry.add("patchproof.github.token", () -> "");   // the app is the only credential
        registry.add("patchproof.mock.github.git-root", GIT_ROOT::toString);
        registry.add("patchproof.work-dir", () -> TMP.resolve("work").toString());
        registry.add("patchproof.data-dir", () -> TMP.resolve("data").toString());
        registry.add("patchproof.runner.mode", () -> "local");
        registry.add("patchproof.jobs.worker-enabled", () -> "false");
        registry.add("patchproof.jobs.retry-base-delay", () -> "0s");
    }

    @MockitoBean JavaMailSender mail;

    @Autowired ObjectMapper json;
    @Autowired JobWorker worker;
    @Autowired JdbcClient jdbc;
    @Autowired GitHubTokenProvider tokens;
    @Autowired MockOsvServer mockOsv;

    final String base = "http://localhost:" + PORT;
    final HttpClient browser = HttpClient.newBuilder().cookieHandler(new CookieManager())
            .followRedirects(HttpClient.Redirect.NEVER).build();

    @BeforeAll
    static void requireMaven() {
        Assumptions.assumeTrue(commandWorks("mvn", "-v"), "mvn is not on PATH");
    }

    @Test
    void installSyncInventoryPushReconcileSignInAndPublish() throws Exception {
        bareRepo("acme", "billing-service", SAMPLES.resolve("billing-service"));
        bareRepo("acme", "legacy-service", SAMPLES.resolve("legacy-service"));
        Path web = TMP.resolve("web-frontend-src");
        Files.createDirectories(web);
        Files.writeString(web.resolve("package.json"), "{\"name\":\"web-frontend\",\"dependencies\":{\"lodash\":\"4.17.20\"}}\n");
        bareRepo("acme", "web-frontend", web);
        // A monorepo: the Maven project lives in backend/, next to an npm frontend/.
        Path platform = TMP.resolve("platform-src");
        run(TMP, "mkdir", "-p", platform.resolve("frontend").toString());
        run(TMP, "cp", "-R", SAMPLES.resolve("billing-service").toString(), platform.resolve("backend").toString());
        Files.writeString(platform.resolve("frontend/package.json"), "{\"name\":\"ui\"}\n");
        bareRepo("acme", "platform", platform);
        worker.drain();   // start-up sync: nothing installed yet
        assertThat(count("SELECT count(*) FROM repository")).isZero();

        // 1. The owner installs the app on two of the three repositories.
        HttpResponse<String> installed = form(base + "/mock-github/apps/patchproof-demo/installations/new",
                Map.of("account", "acme", "selection", "selected"),
                List.of("acme/billing-service", "acme/web-frontend", "acme/platform"));
        assertThat(installed.statusCode()).isEqualTo(302);
        assertThat(installed.headers().firstValue("Location").orElseThrow()).contains("/github?installation_id=1001&setup_action=install");
        assertThat(jdbc.sql("SELECT status FROM github_webhook_delivery WHERE event = 'installation'").query(String.class).single())
                .isEqualTo("QUEUED");
        drain();

        assertThat(jdbc.sql("SELECT full_name FROM repository WHERE enabled ORDER BY full_name").query(String.class).list())
                .containsExactly("acme/billing-service", "acme/platform", "acme/web-frontend");
        assertThat(repo("acme/billing-service", "source")).isEqualTo("GITHUB_APP");
        assertThat(repo("acme/billing-service", "inventory_status")).isEqualTo("OK");
        assertThat(repo("acme/web-frontend", "inventory_status")).isEqualTo("UNSUPPORTED");
        assertThat(repo("acme/platform", "inventory_status")).isEqualTo("OK");
        assertThat(repo("acme/platform", "detected_project_dir")).isEqualTo("backend");
        assertThat(repo("acme/platform", "inventory_note")).contains("in backend/");
        String head1 = head("acme/billing-service");
        assertThat(currentSnapshot("acme/billing-service")).isEqualTo(head1 + "/PATCHPROOF");

        // 2. Installation tokens are limited to one repository.
        String token = tokens.tokenFor("acme/billing-service");
        assertThat(token).startsWith("ghs_mock_");
        RestClient api = RestClient.create(base + "/mock-github/api");
        assertThat(api.get().uri("/repos/acme/billing-service/branches/main").header("Authorization", "Bearer " + token)
                .retrieve().body(JsonNode.class).at("/commit/sha").asString()).isEqualTo(head1);
        assertThatThrownBy(() -> api.get().uri("/repos/acme/legacy-service/branches/main")
                .header("Authorization", "Bearer " + token).retrieve().body(String.class))
                .isInstanceOf(HttpClientErrorException.NotFound.class);

        // 3. A push to the default branch arrives as a webhook and refreshes the inventory at that commit.
        String head2 = commit("acme", "billing-service", "NOTES.md", "release notes\n");
        RestClient.create(base).post().uri("/mock-github/demo/push").header("Content-Type", "application/json")
                .body(Map.of("repository", "acme/billing-service")).retrieve().toBodilessEntity();
        drain();
        assertThat(currentSnapshot("acme/billing-service")).isEqualTo(head2 + "/PATCHPROOF");

        // A repository added by hand that the app was not given: the answer says what to do. Selecting it on GitHub
        // (step 4) connects that same entry.
        signIn("demo-operator");
        assertThat(post("/api/repositories", "{\"fullName\":\"acme/legacy-service\",\"defaultBranch\":\"main\",\"cloneUrl\":"
                + "\"https://github.com/acme/legacy-service.git\"}").statusCode()).isLessThan(300);
        String manualId = repo("acme/legacy-service", "id");
        HttpResponse<String> noAccess = post("/api/repositories/" + manualId + "/inventory");
        assertThat(noAccess.statusCode()).isEqualTo(409);
        assertThat(noAccess.body()).contains("no access to acme/legacy-service").contains("Choose repositories");

        // 4. Missed events: a push and a newly selected repository while PatchProof heard nothing. A sync catches up.
        String head3 = commit("acme", "billing-service", "NOTES.md", "more notes\n");
        Path stateFile = GIT_ROOT.resolve("mock-github.json");
        ObjectNode state = (ObjectNode) json.readTree(stateFile.toFile());
        ((ArrayNode) state.get("installations").get(0).get("repos")).add("acme/legacy-service");
        json.writeValue(stateFile.toFile(), state);
        signIn("demo-operator");
        assertThat(post("/api/github/sync").statusCode()).isEqualTo(202);
        drain();
        assertThat(currentSnapshot("acme/billing-service")).isEqualTo(head3 + "/PATCHPROOF");
        assertThat(repo("acme/legacy-service", "inventory_status")).isEqualTo("OK");
        assertThat(repo("acme/legacy-service", "id")).isEqualTo(manualId);

        // An upgrade of PatchProof clears the inventory commit (V9, V10): the same commit is read again, but only once.
        String refreshes = "SELECT count(*) FROM job WHERE dedupe_key LIKE 'inventory:%:" + head3 + "'";
        int before = count(refreshes);
        jdbc.sql("UPDATE repository SET inventory_commit = NULL WHERE full_name = 'acme/billing-service'").update();
        for (int i = 0; i < 2; i++) {
            assertThat(post("/api/github/sync").statusCode()).isEqualTo(202);
            drain();
        }
        assertThat(count(refreshes)).isEqualTo(before + 1);
        assertThat(repo("acme/billing-service", "inventory_status")).isEqualTo("OK");

        // 5. Webhooks: wrong signature refused, redelivery accepted once.
        byte[] ping = "{\"zen\":\"Keep it logically awesome.\"}".getBytes(StandardCharsets.UTF_8);
        assertThat(webhook("ping", "d-1", ping, "sha256=" + "0".repeat(64)).statusCode()).isEqualTo(401);
        assertThat(webhook("ping", "d-2", ping, WebhookSignature.sign("demo-webhook-secret", ping)).statusCode()).isEqualTo(202);
        HttpResponse<String> again = webhook("ping", "d-2", ping, WebhookSignature.sign("demo-webhook-secret", ping));
        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(again.body()).contains("duplicate");

        // 6. Sign in with GitHub: listed login is an operator, anyone else is refused.
        assertThat(get("/api/auth/me").body()).contains("demo-operator");
        HttpClient stranger = HttpClient.newBuilder().cookieHandler(new CookieManager())
                .followRedirects(HttpClient.Redirect.NEVER).build();
        assertThat(oauth(stranger, "intruder")).endsWith("/?signin=denied");
        assertThat(stranger.send(HttpRequest.newBuilder(URI.create(base + "/api/auth/me")).build(),
                HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(401);

        // 7. Remediation through the installation token opens the PR, patching and building inside backend/.
        mockOsv.useScenario("day2");
        long platformId = jdbc.sql("SELECT id FROM repository WHERE full_name = 'acme/platform'").query(Long.class).single();
        HttpResponse<String> run = post("/api/scans", "{\"repositoryIds\":[" + platformId + "],\"remediate\":true}");
        assertThat(run.statusCode()).isEqualTo(202);
        long runId = json.readTree(run.body()).get("id").asLong();
        drain();
        assertThat(jdbc.sql("SELECT outcome FROM remediation_attempt WHERE scan_run_id = :r").param("r", runId)
                .query(String.class).single()).isEqualTo("PR_READY");
        assertThat(json.readTree(stateFile.toFile()).get("pulls").get(0).get("repo").asString()).isEqualTo("acme/platform");
        assertThat(jdbc.sql("SELECT plan->'changes'->0->>'file' FROM remediation_attempt WHERE scan_run_id = :r")
                .param("r", runId).query(String.class).single()).isEqualTo("backend/pom.xml");

        // 8. Deselecting a repository and uninstalling the app disable repositories but keep their history.
        form(base + "/mock-github/apps/patchproof-demo/installations/new", Map.of("account", "acme", "selection", "selected"),
                List.of("acme/billing-service", "acme/legacy-service", "acme/platform"));
        drain();
        assertThat(repo("acme/web-frontend", "enabled")).isEqualTo("false");
        assertThat(repo("acme/web-frontend", "removed_at")).isNotNull();

        HttpResponse<String> uninstall = form(base + "/mock-github/settings/installations/1001/delete", Map.of(), List.of());
        assertThat(uninstall.statusCode()).isEqualTo(302);
        drain();
        assertThat(count("SELECT count(*) FROM repository WHERE enabled")).isZero();
        assertThat(count("SELECT count(*) FROM github_installation WHERE deleted_at IS NOT NULL")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM dependency_snapshot")).isGreaterThanOrEqualTo(4);
    }

    // --- helpers -----------------------------------------------------------------------------------------------

    private void drain() {
        for (int i = 0; i < 10 && worker.drain() > 0; i++) {
            // jobs can queue more jobs (sync → inventory refresh → …)
        }
    }

    private String repo(String fullName, String column) {
        return jdbc.sql("SELECT " + column + "::text FROM repository WHERE full_name = :n").param("n", fullName)
                .query(String.class).optional().orElse(null);
    }

    private String currentSnapshot(String fullName) {
        return jdbc.sql("""
                        SELECT d.commit_sha || '/' || d.source FROM repository r
                        JOIN dependency_snapshot d ON d.id = r.current_snapshot_id WHERE r.full_name = :n""")
                .param("n", fullName).query(String.class).single();
    }

    private int count(String sql) {
        return jdbc.sql(sql).query(Integer.class).single();
    }

    private String head(String fullName) throws Exception {
        return run(TMP, "git", "--git-dir", GIT_ROOT.resolve(fullName + ".git").toString(), "rev-parse", "main").strip();
    }

    private void bareRepo(String owner, String name, Path source) throws Exception {
        Path src = TMP.resolve("src-" + name);
        run(TMP, "cp", "-R", source.toString(), src.toString());
        run(TMP, "rm", "-rf", src.resolve("target").toString());
        Path bare = GIT_ROOT.resolve(owner).resolve(name + ".git");
        Files.createDirectories(bare.getParent());
        run(src, "git", "init", "-q", "-b", "main");
        run(src, "git", "add", "-A");
        run(src, "git", "-c", "user.name=Dev", "-c", "user.email=dev@example.invalid", "commit", "-q", "-m", "init");
        run(TMP, "git", "init", "-q", "--bare", "-b", "main", bare.toString());
        run(src, "git", "push", "-q", bare.toString(), "main");
    }

    private String commit(String owner, String name, String file, String content) throws Exception {
        Path src = TMP.resolve("src-" + name);
        Files.writeString(src.resolve(file), content);
        run(src, "git", "add", "-A");
        run(src, "git", "-c", "user.name=Dev", "-c", "user.email=dev@example.invalid", "commit", "-q", "-m", "change");
        run(src, "git", "push", "-q", GIT_ROOT.resolve(owner).resolve(name + ".git").toString(), "main");
        return run(src, "git", "rev-parse", "HEAD").strip();
    }

    private HttpResponse<String> form(String url, Map<String, String> fields, List<String> repos) throws Exception {
        StringBuilder body = new StringBuilder();
        fields.forEach((k, v) -> body.append(body.isEmpty() ? "" : "&").append(enc(k)).append('=').append(enc(v)));
        repos.forEach(r -> body.append(body.isEmpty() ? "" : "&").append("repo=").append(enc(r)));
        return browser.send(HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Runs the OAuth dance in a cookie-keeping client; returns where PatchProof finally redirects. */
    private String oauth(HttpClient client, String login) throws Exception {
        var start = client.send(HttpRequest.newBuilder(URI.create(base + "/oauth2/authorization/github")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(start.statusCode()).isEqualTo(302);
        URI authorize = URI.create(start.headers().firstValue("Location").orElseThrow());
        assertThat(authorize.toString()).startsWith(base + "/mock-github/login/oauth/authorize").contains("client_id=Iv1.patchproofdemo");
        Map<String, String> q = query(authorize.getRawQuery());
        String body = "client_id=" + enc(q.get("client_id")) + "&redirect_uri=" + enc(q.get("redirect_uri"))
                + "&state=" + enc(q.get("state")) + "&login=" + enc(login);
        var approved = client.send(HttpRequest.newBuilder(URI.create(base + "/mock-github/login/oauth/authorize"))
                .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        var callback = client.send(HttpRequest.newBuilder(URI.create(approved.headers().firstValue("Location").orElseThrow())).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(callback.statusCode()).isEqualTo(302);
        return callback.headers().firstValue("Location").orElseThrow();
    }

    private void signIn(String login) throws Exception {
        assertThat(oauth(browser, login)).isEqualTo(base + "/");
    }

    private HttpResponse<String> get(String path) throws Exception {
        return browser.send(HttpRequest.newBuilder(URI.create(base + path)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path) throws Exception {
        return post(path, "{}");
    }

    /** POST as the signed-in browser, echoing the XSRF cookie like the dashboard does. */
    private HttpResponse<String> post(String path, String jsonBody) throws Exception {
        get("/api/auth/csrf");
        String xsrf = ((CookieManager) browser.cookieHandler().orElseThrow()).getCookieStore().getCookies().stream()
                .filter(c -> c.getName().equals("XSRF-TOKEN")).findFirst().orElseThrow().getValue();
        return browser.send(HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json")
                .header("X-XSRF-TOKEN", xsrf).POST(HttpRequest.BodyPublishers.ofString(jsonBody)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> webhook(String event, String delivery, byte[] body, String signature) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(base + "/api/github/webhook"))
                .header("Content-Type", "application/json").header("X-GitHub-Event", event)
                .header("X-GitHub-Delivery", delivery).header("X-Hub-Signature-256", signature)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        Matcher m = Pattern.compile("([^&=]+)=([^&]*)").matcher(raw);
        while (m.find()) out.put(m.group(1), java.net.URLDecoder.decode(m.group(2), StandardCharsets.UTF_8));
        return out;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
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
}
