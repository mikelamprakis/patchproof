package dev.patchproof.github;

import dev.patchproof.config.PatchProofProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.Principal;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;
import tools.jackson.databind.JsonNode;

/**
 * One-click GitHub App setup through GitHub's manifest flow
 * (https://docs.github.com/en/apps/sharing-github-apps/registering-a-github-app-from-a-manifest):
 * <ol>
 *   <li>The dashboard asks for a manifest. PatchProof answers with the app's name, URLs, permissions and events
 *       and a random {@code state} kept in the browser session.</li>
 *   <li>The browser posts the manifest to GitHub, where the person confirms "Create GitHub App".</li>
 *   <li>GitHub redirects back to {@code /api/github/setup/callback} with a one-hour code. PatchProof checks the
 *       state against the session and exchanges the code for the app's ID, private key, OAuth client and webhook
 *       secret, which {@link GitHubAppCredentials} stores and starts using at once.</li>
 * </ol>
 * Only possible while no app is configured. Before anyone can sign in, the person must prove they run this
 * PatchProof with the setup code printed in its log at start-up; a signed-in operator needs no code. The browser
 * that completed the setup may then claim the app: its first "Sign in with GitHub" makes that user an operator.
 */
@RestController
public class GitHubAppSetup {

    public static final String CLAIM_ATTRIBUTE = "patchproof.setup.claim";
    /** Set with the claim: the first GitHub sign-in returns to the setup page for its last step (install). */
    public static final String RETURN_ATTRIBUTE = "patchproof.setup.return";
    private static final String STATE_ATTRIBUTE = "patchproof.setup.state";
    private static final Logger log = LoggerFactory.getLogger(GitHubAppSetup.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    /** What a remediation needs; the installation token for each job is narrowed further (see GitHubAppAuth). */
    static final Map<String, String> PERMISSIONS = Map.of(
            "contents", "write", "pull_requests", "write", "statuses", "write", "metadata", "read",
            "actions", "write");   // start integration test workflows
    /** Installation events arrive without subscribing; these are the extra ones PatchProof acts on. */
    static final List<String> EVENTS = List.of("push");

    public record ManifestRequest(String setupCode, String name, String organization, Boolean webhooks) {}

    private final PatchProofProperties props;
    private final GitHubAppCredentials credentials;
    private final InstallationSync sync;
    private final RestClient http;
    private final String setupCode = random(12);

    public GitHubAppSetup(PatchProofProperties props, GitHubAppCredentials credentials, InstallationSync sync) {
        this.props = props;
        this.credentials = credentials;
        this.sync = sync;
        this.http = RestClient.builder().baseUrl(props.github().apiUrl())
                .defaultHeader(HttpHeaders.ACCEPT, "application/vnd.github+json")
                .defaultHeader("X-GitHub-Api-Version", "2022-11-28").build();
    }

    /** The code that proves the person setting up runs this PatchProof (they can read its log). */
    public String setupCode() {
        return setupCode;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void announce() {
        if (credentials.configured()) return;
        log.warn("""

                ------------------------------------------------------------------------------------------
                 PatchProof is not connected to GitHub yet. Open {}/setup and enter the setup code
                     {}
                 to create its GitHub App in one click. (The code changes on every restart.)
                ------------------------------------------------------------------------------------------""",
                props.publicUrl(), setupCode);
    }

    @GetMapping("/api/github/setup")
    public Map<String, Object> status(Principal principal) {
        Map<String, Object> out = new LinkedHashMap<>();
        boolean configured = credentials.configured();
        out.put("configured", configured);
        out.put("source", !configured ? null : credentials.fromConfig() ? "config" : "setup");
        out.put("codeRequired", principal == null);
        out.put("publicUrl", props.publicUrl());
        out.put("webhooksSuggested", publiclyReachable(props.publicUrl()));
        out.put("suggestedName", "PatchProof " + random(2));
        out.put("permissions", PERMISSIONS);
        if (configured) {
            var app = credentials.app();
            var stored = credentials.stored();
            out.put("appName", stored.map(GitHubAppCredentials.Stored::name).orElse(app.slug()));
            out.put("slug", app.slug());
            out.put("owner", stored.map(GitHubAppCredentials.Stored::ownerLogin).orElse(null));
            out.put("ownerType", stored.map(GitHubAppCredentials.Stored::ownerType).orElse(null));
            out.put("appUrl", stored.map(GitHubAppCredentials.Stored::htmlUrl).orElse(null));
            out.put("installUrl", app.slug() == null ? null
                    : props.github().webUrl() + "/apps/" + app.slug() + "/installations/new");
            out.put("signInConfigured", app.signInConfigured());
            out.put("webhooksConfigured", app.webhookSecret() != null && !app.webhookSecret().isBlank());
        }
        return out;
    }

    /** Step 1: the manifest and where to post it. The browser submits it to GitHub as a form. */
    @PostMapping("/api/github/setup/manifest")
    public Map<String, Object> manifest(@RequestBody ManifestRequest req, Principal principal, HttpServletRequest request) {
        if (credentials.configured()) throw new ResponseStatusException(HttpStatus.CONFLICT, "a GitHub App is already configured");
        if (principal == null && (req.setupCode() == null || !MessageDigest.isEqual(
                setupCode.getBytes(StandardCharsets.UTF_8), req.setupCode().strip().getBytes(StandardCharsets.UTF_8)))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "That setup code is not right. Copy it from the PatchProof log; it changes on every restart.");
        }
        String name = req.name() == null ? "" : req.name().strip();
        if (!name.matches("[A-Za-z0-9][A-Za-z0-9 ._-]{1,33}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "The app name needs 2–34 letters, digits, spaces, dots, dashes or underscores.");
        }
        String org = req.organization() == null ? "" : req.organization().strip();
        if (!org.isEmpty() && !org.matches("[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "That is not a valid GitHub organization name.");
        }

        String state = random(16);
        HttpSession session = request.getSession(true);
        session.setAttribute(STATE_ATTRIBUTE, state);

        String base = props.publicUrl();
        // The OAuth callback Spring Security will compute ({baseUrl}/login/oauth2/code/github): this request's own
        // base URL, which behind the dev proxy is the backend's. The public URL's variant is added when different.
        Set<String> callbacks = new LinkedHashSet<>();
        callbacks.add(ServletUriComponentsBuilder.fromContextPath(request).build().toUriString() + "/login/oauth2/code/github");
        callbacks.add(base + "/login/oauth2/code/github");

        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("name", name);
        manifest.put("url", base);
        manifest.put("description", "Finds vulnerable dependencies and opens verified upgrade pull requests.");
        if (Boolean.TRUE.equals(req.webhooks())) {
            manifest.put("hook_attributes", Map.of("url", base + "/api/github/webhook", "active", true));
        }
        manifest.put("redirect_url", base + "/api/github/setup/callback");
        manifest.put("callback_urls", List.copyOf(callbacks));
        manifest.put("setup_url", base + "/github");
        manifest.put("setup_on_update", true);
        manifest.put("public", false);
        manifest.put("default_permissions", PERMISSIONS);
        manifest.put("default_events", Boolean.TRUE.equals(req.webhooks()) ? EVENTS : List.of());
        manifest.put("request_oauth_on_install", false);

        String web = props.github().webUrl();
        String action = (org.isEmpty() ? web + "/settings/apps/new" : web + "/organizations/" + org + "/settings/apps/new")
                + "?state=" + state;
        return Map.of("action", action, "manifest", manifest);
    }

    /** Step 3: GitHub sends the browser back here with the code; trade it for the app's credentials. */
    @GetMapping("/api/github/setup/callback")
    public ResponseEntity<Void> callback(@RequestParam(required = false) String code,
                                         @RequestParam(required = false) String state, HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        Object expected = session == null ? null : session.getAttribute(STATE_ATTRIBUTE);
        if (code == null || state == null || expected == null || !MessageDigest.isEqual(
                expected.toString().getBytes(StandardCharsets.UTF_8), state.getBytes(StandardCharsets.UTF_8))) {
            return back("error", "This setup link is not from this browser's setup, or it was already used. Start again.");
        }
        session.removeAttribute(STATE_ATTRIBUTE);
        if (credentials.configured()) return back("error", "A GitHub App is already configured.");
        if (!code.matches("[A-Za-z0-9_-]{1,100}")) return back("error", "GitHub sent an unexpected code. Start again.");
        try {
            JsonNode app = http.post().uri("/app-manifests/{code}/conversions", code).retrieve().body(JsonNode.class);
            if (app == null) throw new IllegalStateException("empty answer");
            var stored = credentials.save(app);
            session.setAttribute(CLAIM_ATTRIBUTE, stored.id());
            session.setAttribute(RETURN_ATTRIBUTE, Boolean.TRUE);
            sync.request(null);
            return back("done", "1");
        } catch (RuntimeException e) {
            log.warn("GitHub App setup failed: {}", e.getMessage());
            return back("error", "GitHub did not hand over the new app's credentials (" + e.getMessage()
                    + "). The code is valid for one hour and works once; start again if it expired.");
        }
    }

    private ResponseEntity<Void> back(String key, String value) {
        URI target = URI.create(props.publicUrl() + "/setup?" + key + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8));
        return ResponseEntity.status(HttpStatus.FOUND).location(target).build();
    }

    /** Whether GitHub could plausibly reach this URL, which webhooks need. */
    static boolean publiclyReachable(String url) {
        try {
            String host = URI.create(url).getHost();
            if (host == null) return false;
            host = host.toLowerCase(java.util.Locale.ROOT);
            return !(host.equals("localhost") || host.endsWith(".localhost") || host.endsWith(".local")
                    || host.endsWith(".internal") || host.equals("::1") || host.equals("[::1]")
                    || host.matches("127\\..*|10\\..*|192\\.168\\..*|172\\.(1[6-9]|2\\d|3[01])\\..*|0\\.0\\.0\\.0"));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String random(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }
}
