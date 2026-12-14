package dev.patchproof;

import static org.assertj.core.api.Assertions.assertThat;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.github.GitHubAppCredentials;
import dev.patchproof.github.GitHubAppSetup;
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
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * One-click GitHub App setup, end to end against the mock GitHub over real HTTP, starting from a PatchProof with
 * no app configured: setup code → manifest → "Create GitHub App" → callback → credentials stored owner-only and used
 * at once (no restart) → install → signed webhook with the new secret → sync with a JWT from the new key → the
 * creating browser claims the app with "Sign in with GitHub" while strangers stay out → credentials survive a restart.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("demo")
@Testcontainers
class GitHubAppSetupAcceptanceTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    static final Path TMP;
    static final int PORT;

    static {
        try {
            TMP = Files.createTempDirectory("patchproof-setup-");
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
        registry.add("patchproof.github.token", () -> "");
        registry.add("patchproof.github.app.id", () -> "");               // nothing configured: the setup creates it
        registry.add("patchproof.github.app.webhook-secret", () -> "");
        registry.add("patchproof.github.app.refresh-inventory", () -> "false");
        registry.add("patchproof.data-dir", () -> TMP.resolve("data").toString());
        registry.add("patchproof.demo.mock-github.git-root", () -> TMP.resolve("git").toString());
        registry.add("patchproof.work-dir", () -> TMP.resolve("work").toString());
        registry.add("patchproof.runner.mode", () -> "local");
        registry.add("patchproof.jobs.worker-enabled", () -> "false");
    }

    @MockitoBean JavaMailSender mail;

    @Autowired ObjectMapper json;
    @Autowired JobWorker worker;
    @Autowired JdbcClient jdbc;
    @Autowired GitHubTokenProvider tokens;
    @Autowired GitHubAppSetup setup;
    @Autowired GitHubAppCredentials credentials;
    @Autowired PatchProofProperties props;

    final String base = "http://localhost:" + PORT;
    final HttpClient browser = client();

    @Test
    void createInstallClaimAndRestart() throws Exception {
        bareRepo("acme", "svc");

        // 0. A fresh PatchProof: no app, no GitHub sign-in, the setup is offered.
        assertThat(json.readTree(get(browser, "/api/auth/providers").body()).get("setup").asBoolean()).isTrue();
        JsonNode before = json.readTree(get(browser, "/api/github/setup").body());
        assertThat(before.get("configured").asBoolean()).isFalse();
        assertThat(before.get("codeRequired").asBoolean()).isTrue();

        // 1. Without the setup code from the log, nobody gets a manifest.
        assertThat(post(browser, "/api/github/setup/manifest",
                "{\"setupCode\":\"guess\",\"name\":\"PatchProof Test\",\"webhooks\":true}").statusCode()).isEqualTo(403);
        HttpResponse<String> res = post(browser, "/api/github/setup/manifest",
                "{\"setupCode\":\"" + setup.setupCode() + "\",\"name\":\"PatchProof Test\",\"webhooks\":true}");
        assertThat(res.statusCode()).isEqualTo(200);
        JsonNode answer = json.readTree(res.body());
        String action = answer.get("action").asString();
        JsonNode manifest = answer.get("manifest");
        assertThat(action).startsWith(base + "/mock-github/settings/apps/new?state=");
        assertThat(manifest.get("redirect_url").asString()).isEqualTo(base + "/api/github/setup/callback");
        assertThat(manifest.get("hook_attributes").get("url").asString()).isEqualTo(base + "/api/github/webhook");
        assertThat(manifest.get("callback_urls").toString()).contains(base + "/login/oauth2/code/github");
        assertThat(manifest.get("default_permissions").get("contents").asString()).isEqualTo("write");
        assertThat(manifest.get("public").asBoolean()).isFalse();

        // 2. The browser posts the manifest to GitHub; the person confirms "Create GitHub App".
        HttpResponse<String> page = form(browser, action, Map.of("manifest", manifest.toString()));
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("Create GitHub App");
        String state = query(URI.create(action).getRawQuery()).get("state");
        HttpResponse<String> created = form(browser, base + "/mock-github/settings/apps/new/confirm",
                Map.of("manifest", manifest.toString(), "state", state, "owner", "pat-owner", "name", "PatchProof Test"));
        assertThat(created.statusCode()).isEqualTo(302);
        String callback = created.headers().firstValue("Location").orElseThrow();
        assertThat(callback).startsWith(base + "/api/github/setup/callback?code=");

        // 3. The callback from another browser is refused: the state belongs to the session that started.
        HttpResponse<String> foreign = get(client(), callback.substring(base.length()));
        assertThat(foreign.headers().firstValue("Location").orElseThrow()).contains("/setup?error=");
        assertThat(credentials.configured()).isFalse();

        // 4. GitHub sends the right browser back; PatchProof trades the code for the credentials and stores them.
        HttpResponse<String> done = get(browser, callback.substring(base.length()));
        assertThat(done.statusCode()).isEqualTo(302);
        assertThat(done.headers().firstValue("Location").orElseThrow()).isEqualTo(base + "/setup?done=1");
        Path dir = TMP.resolve("data/github-app");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(dir))).isEqualTo("rwx------");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("private-key.pem")))).isEqualTo("rw-------");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("app.json")))).isEqualTo("rw-------");
        assertThat(Files.readString(dir.resolve("private-key.pem"))).contains("PRIVATE KEY");

        JsonNode after = json.readTree(get(browser, "/api/github/setup").body());
        assertThat(after.get("configured").asBoolean()).isTrue();
        assertThat(after.get("source").asString()).isEqualTo("setup");
        assertThat(after.get("slug").asString()).isEqualTo("patchproof-test");
        assertThat(after.get("installUrl").asString()).isEqualTo(base + "/mock-github/apps/patchproof-test/installations/new");
        assertThat(after.get("webhooksConfigured").asBoolean()).isTrue();
        assertThat(after.toString()).doesNotContain("PRIVATE KEY").doesNotContain("clientSecret");
        JsonNode providers = json.readTree(get(browser, "/api/auth/providers").body());
        assertThat(providers.get("github").asBoolean()).isTrue();
        assertThat(providers.get("setup").asBoolean()).isFalse();

        // 5. Once configured, the setup is closed and the used callback cannot be replayed.
        assertThat(post(browser, "/api/github/setup/manifest",
                "{\"setupCode\":\"" + setup.setupCode() + "\",\"name\":\"Another\"}").statusCode()).isEqualTo(409);
        assertThat(get(browser, callback.substring(base.length())).headers().firstValue("Location").orElseThrow())
                .contains("/setup?error=");

        // 6. Installing the new app: the mock signs the webhook with the new secret, the sync authenticates with a
        //    JWT from the stored key, and the repository arrives without a restart.
        worker.drain();
        HttpResponse<String> installed = form(browser, base + "/mock-github/apps/patchproof-test/installations/new",
                Map.of("account", "acme", "selection", "all"));
        assertThat(installed.statusCode()).isEqualTo(302);
        assertThat(jdbc.sql("SELECT status FROM github_webhook_delivery WHERE event = 'installation'")
                .query(String.class).single()).isEqualTo("QUEUED");
        worker.drain();
        assertThat(jdbc.sql("SELECT source FROM repository WHERE full_name = 'acme/svc'").query(String.class).single())
                .isEqualTo("GITHUB_APP");
        assertThat(tokens.tokenFor("acme/svc")).startsWith("ghs_mock_");

        // 7. The browser that created the app claims it: its first GitHub sign-in becomes an operator, once.
        assertThat(oauth(browser, "org-admin")).isEqualTo(base + "/setup");   // back to the setup for the install step
        assertThat(get(browser, "/api/auth/me").body()).contains("org-admin");
        assertThat(oauth(client(), "intruder")).endsWith("/?signin=denied");
        HttpClient owner = client();
        assertThat(oauth(owner, "pat-owner")).isEqualTo(base + "/");   // the personal account that owns the app
        assertThat(json.readTree(Files.readString(dir.resolve("app.json"))).get("operators").toString())
                .contains("pat-owner").contains("org-admin");

        // 8. After a restart the stored app is picked up again.
        GitHubAppCredentials reloaded = new GitHubAppCredentials(props, json);
        assertThat(reloaded.configured()).isTrue();
        assertThat(reloaded.app().id()).isEqualTo(credentials.app().id());
        assertThat(reloaded.operators()).contains("pat-owner", "org-admin");
    }

    // --- helpers ----------------------------------------------------------------------------------------------------

    private static HttpClient client() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager()).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    private void bareRepo(String owner, String name) throws Exception {
        Path src = TMP.resolve("src-" + name);
        Files.createDirectories(src);
        Files.writeString(src.resolve("README.md"), "# " + name + "\n");
        run(src, "git", "init", "-q", "-b", "main");
        run(src, "git", "add", "-A");
        run(src, "git", "-c", "user.name=Dev", "-c", "user.email=dev@example.invalid", "commit", "-q", "-m", "init");
        Path bare = TMP.resolve("git").resolve(owner).resolve(name + ".git");
        Files.createDirectories(bare.getParent());
        run(TMP, "git", "init", "-q", "--bare", "-b", "main", bare.toString());
        run(src, "git", "push", "-q", bare.toString(), "main");
    }

    /** Runs the OAuth dance in a cookie-keeping client; returns where PatchProof finally redirects. */
    private String oauth(HttpClient client, String login) throws Exception {
        var start = get(client, "/oauth2/authorization/github");
        assertThat(start.statusCode()).isEqualTo(302);
        URI authorize = URI.create(start.headers().firstValue("Location").orElseThrow());
        assertThat(authorize.toString()).startsWith(base + "/mock-github/login/oauth/authorize")
                .contains("client_id=" + credentials.app().clientId());
        Map<String, String> q = query(authorize.getRawQuery());
        var approved = form(client, base + "/mock-github/login/oauth/authorize", Map.of("client_id", q.get("client_id"),
                "redirect_uri", q.get("redirect_uri"), "state", q.get("state"), "login", login));
        var back = client.send(HttpRequest.newBuilder(URI.create(approved.headers().firstValue("Location").orElseThrow())).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(back.statusCode()).isEqualTo(302);
        return back.headers().firstValue("Location").orElseThrow();
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + path)).build(), HttpResponse.BodyHandlers.ofString());
    }

    /** POST JSON, echoing the XSRF cookie like the dashboard does. */
    private HttpResponse<String> post(HttpClient client, String path, String body) throws Exception {
        get(client, "/api/auth/csrf");
        String xsrf = ((CookieManager) client.cookieHandler().orElseThrow()).getCookieStore().getCookies().stream()
                .filter(c -> c.getName().equals("XSRF-TOKEN")).findFirst().orElseThrow().getValue();
        return client.send(HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json")
                .header("X-XSRF-TOKEN", xsrf).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> form(HttpClient client, String url, Map<String, String> fields) throws Exception {
        StringBuilder body = new StringBuilder();
        fields.forEach((k, v) -> body.append(body.isEmpty() ? "" : "&").append(enc(k)).append('=').append(enc(v)));
        return client.send(HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(), HttpResponse.BodyHandlers.ofString());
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

    private static void run(Path dir, String... command) throws Exception {
        Process p = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!p.waitFor(2, TimeUnit.MINUTES) || p.exitValue() != 0) {
            throw new IllegalStateException(String.join(" ", command) + " failed:\n" + out);
        }
    }
}
