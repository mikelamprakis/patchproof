package dev.patchproof.demo;

import static dev.patchproof.demo.MockGitHubServer.esc;
import static dev.patchproof.demo.MockGitHubServer.page;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.demo.MockGitHubServer.CreatedApp;
import dev.patchproof.demo.MockGitHubServer.Installation;
import dev.patchproof.demo.MockGitHubServer.Issued;
import dev.patchproof.demo.MockGitHubServer.State;
import dev.patchproof.github.GitHubAppAuth;
import dev.patchproof.github.WebhookSignature;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The GitHub App half of the mock GitHub: app JWT verification, installation tokens, the install page where an
 * account owner picks repositories, the OAuth pages behind "Sign in with GitHub", and signed webhook deliveries
 * to PatchProof. Behaves like github.com for the calls PatchProof makes; demo profile only.
 */
@RestController
@RequestMapping("/mock-github")
@ConditionalOnProperty(prefix = "patchproof.demo.mock-github", name = "enabled", havingValue = "true")
public class MockGitHubApp {

    private static final Logger log = LoggerFactory.getLogger(MockGitHubApp.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private record Code(String login, String redirectUri, Instant expiresAt) {}

    /** The app the mock plays: the configured demo app, or else the one created through the manifest flow. */
    private record Identity(String id, String slug, String clientId, String clientSecret, String webhookSecret,
                            String publicKey) {
        boolean signInConfigured() {
            return clientId != null && !clientId.isBlank() && clientSecret != null && !clientSecret.isBlank();
        }
    }

    private record Conversion(Map<String, Object> body, Instant expiresAt) {}

    private final MockGitHubServer server;
    private final PatchProofProperties props;
    private final ObjectMapper json;
    private final Environment env;
    private final RestClient http = RestClient.create();
    private final Map<String, Code> codes = new ConcurrentHashMap<>();
    private final Map<String, String> userTokens = new ConcurrentHashMap<>();
    private final Map<String, Conversion> conversions = new ConcurrentHashMap<>();

    public MockGitHubApp(MockGitHubServer server, PatchProofProperties props, ObjectMapper json, Environment env) {
        this.server = server;
        this.props = props;
        this.json = json;
        this.env = env;
        ensureDemoKey();
    }

    // --- app authentication -------------------------------------------------------------------------------------

    @GetMapping("/api/app/installations")
    public List<Map<String, Object>> installations(@RequestHeader(value = "Authorization", required = false) String auth,
                                                   @RequestParam(defaultValue = "1") int page,
                                                   @RequestParam(name = "per_page", defaultValue = "30") int perPage) {
        verifyJwt(auth);
        synchronized (server) {
            List<Map<String, Object>> all = server.load().installations.stream().map(this::installationJson).toList();
            return slice(all, page, perPage);
        }
    }

    @GetMapping("/api/app/installations/{id}")
    public Map<String, Object> installation(@PathVariable long id,
                                            @RequestHeader(value = "Authorization", required = false) String auth) {
        verifyJwt(auth);
        synchronized (server) {
            return installationJson(find(server.load(), id));
        }
    }

    @PostMapping("/api/app/installations/{id}/access_tokens")
    public ResponseEntity<Map<String, Object>> accessToken(@PathVariable long id, @RequestBody(required = false) JsonNode req,
                                                           @RequestHeader(value = "Authorization", required = false) String auth) {
        verifyJwt(auth);
        Set<String> repos = null;
        synchronized (server) {
            Installation inst = find(server.load(), id);
            List<String> covered = server.installationRepos(inst);
            if (req != null && req.has("repositories")) {
                repos = new LinkedHashSet<>();
                for (JsonNode n : req.get("repositories")) {
                    String full = inst.account + "/" + n.asString();
                    if (!covered.contains(full)) {
                        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
                                "There is at least one repository that does not exist or is not accessible to the parent installation.");
                    }
                    repos.add(full);
                }
            }
        }
        String token = "ghs_mock_" + random(18);
        Instant expires = Instant.now().plus(Duration.ofHours(1));
        server.issued.put(token, new Issued(id, repos, expires));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token", token);
        body.put("expires_at", expires.toString());
        body.put("permissions", req != null && req.has("permissions") ? req.get("permissions") : Map.of());
        return ResponseEntity.status(HttpStatus.CREATED).body(body);
    }

    @GetMapping("/api/installation/repositories")
    public Map<String, Object> installationRepositories(@RequestHeader(value = "Authorization", required = false) String auth,
                                                        @RequestParam(defaultValue = "1") int page,
                                                        @RequestParam(name = "per_page", defaultValue = "30") int perPage) {
        Issued t = installationToken(auth);
        synchronized (server) {
            State s = server.load();
            Installation inst = find(s, t.installationId());
            List<String> repos = server.installationRepos(inst).stream()
                    .filter(r -> t.repos() == null || t.repos().contains(r)).toList();
            List<Map<String, Object>> all = new ArrayList<>();
            for (String r : repos) all.add(repoJson(s, r));
            server.save(s);   // repo ids are assigned on first sight
            return Map.of("total_count", all.size(), "repositories", slice(all, page, perPage));
        }
    }

    @GetMapping("/api/repos/{owner}/{name}/branches/{branch}")
    public Map<String, Object> branch(@PathVariable String owner, @PathVariable String name, @PathVariable String branch,
                                      @RequestHeader(value = "Authorization", required = false) String auth) {
        String repo = server.validRepo(owner, name);
        server.checkAuth(auth, repo);
        String sha = server.resolve(repo, branch);
        if (sha == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Branch not found");
        return Map.of("name", branch, "commit", Map.of("sha", sha));
    }

    // --- OAuth ("Sign in with GitHub") ---------------------------------------------------------------------------

    @GetMapping(value = "/login/oauth/authorize", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> authorizePage(@RequestParam("client_id") String clientId,
                                                @RequestParam("redirect_uri") String redirectUri,
                                                @RequestParam(defaultValue = "") String state) {
        checkClient(clientId, redirectUri);
        String body = "<h1>Authorize PatchProof</h1><p class=muted>Mock GitHub sign-in. Pick the GitHub user to sign "
                + "in as. PatchProof only lets in the logins it is configured for.</p>"
                + "<form method=post action=\"" + esc(server.webUrl()) + "/login/oauth/authorize\">"
                + "<input type=hidden name=client_id value=\"" + esc(clientId) + "\">"
                + "<input type=hidden name=redirect_uri value=\"" + esc(redirectUri) + "\">"
                + "<input type=hidden name=state value=\"" + esc(state) + "\">"
                + "<p><label>GitHub username<br><input name=login value=\"demo-operator\" required pattern=\"[A-Za-z0-9-]{1,39}\"></label></p>"
                + "<p><button type=submit>Authorize PatchProof</button></p></form>";
        return page("Authorize PatchProof", body);
    }

    @PostMapping(value = "/login/oauth/authorize", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<Void> authorize(@RequestParam MultiValueMap<String, String> form) {
        String clientId = form.getFirst("client_id");
        String redirectUri = form.getFirst("redirect_uri");
        String login = form.getFirst("login");
        checkClient(clientId, redirectUri);
        if (login == null || !login.matches("[A-Za-z0-9-]{1,39}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        String code = random(16);
        codes.put(code, new Code(login, redirectUri, Instant.now().plus(Duration.ofMinutes(10))));
        String target = redirectUri + (redirectUri.contains("?") ? "&" : "?") + "code=" + enc(code)
                + "&state=" + enc(form.getFirst("state") == null ? "" : form.getFirst("state"));
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(target)).build();
    }

    @PostMapping(value = "/login/oauth/access_token", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> exchange(@RequestParam MultiValueMap<String, String> form) {
        Identity app = app();
        if (app == null || !app.signInConfigured() || !app.clientId().equals(form.getFirst("client_id"))
                || !app.clientSecret().equals(form.getFirst("client_secret"))) {
            return Map.of("error", "incorrect_client_credentials");
        }
        Code code = form.getFirst("code") == null ? null : codes.remove(form.getFirst("code"));
        if (code == null || code.expiresAt().isBefore(Instant.now())
                || (form.getFirst("redirect_uri") != null && !code.redirectUri().equals(form.getFirst("redirect_uri")))) {
            return Map.of("error", "bad_verification_code");
        }
        String token = "ghu_mock_" + random(18);
        userTokens.put(token, code.login());
        return Map.of("access_token", token, "token_type", "bearer", "scope", "");
    }

    @GetMapping("/api/user")
    public Map<String, Object> user(@RequestHeader(value = "Authorization", required = false) String auth) {
        String login = userLogin(auth);
        return Map.of("login", login, "id", Math.abs((long) login.hashCode()), "name", login, "type", "User");
    }

    @GetMapping("/api/user/installations")
    public Map<String, Object> userInstallations(@RequestHeader(value = "Authorization", required = false) String auth) {
        userLogin(auth);
        synchronized (server) {
            List<Map<String, Object>> all = server.load().installations.stream().map(this::installationJson).toList();
            return Map.of("total_count", all.size(), "installations", all);
        }
    }

    // --- install / configure pages --------------------------------------------------------------------------------

    @GetMapping(value = "/apps/{slug}/installations/new", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> installPage(@PathVariable String slug) {
        Identity app = checkSlug(slug);
        StringBuilder h = new StringBuilder("<h1>Install " + esc(app.slug()) + "</h1><p class=muted>Mock GitHub. "
                + "Choose the account and the repositories PatchProof may access. Accounts are the owner folders in "
                + "<code>" + esc(server.gitRoot().toString()) + "</code>.</p>");
        List<String> owners = server.owners();
        if (owners.isEmpty()) h.append("<p>No repositories yet. Run <code>demo/run-github-app.sh</code> to create some.</p>");
        synchronized (server) {
            State s = server.load();
            for (String owner : owners) {
                Installation existing = s.installations.stream().filter(i -> i.account.equals(owner)).findFirst().orElse(null);
                h.append(selectionForm(owner, existing));
            }
        }
        return page("Install " + app.slug(), h.toString());
    }

    @GetMapping(value = {"/settings/installations/{id}", "/organizations/{org}/settings/installations/{id}"},
            produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> configurePage(@PathVariable long id) {
        Identity app = app();
        if (app == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        synchronized (server) {
            Installation inst = find(server.load(), id);
            String h = "<h1>" + esc(app.slug()) + " on " + esc(inst.account) + "</h1><p class=muted>Mock GitHub "
                    + "installation settings. Changing the selection sends PatchProof an "
                    + "<code>installation_repositories</code> webhook.</p>" + selectionForm(inst.account, inst)
                    + "<h2>Danger zone</h2><form method=post action=\"" + esc(server.webUrl()) + "/settings/installations/"
                    + inst.id + "/delete\"><button class=danger type=submit>Uninstall " + esc(app.slug()) + "</button></form>";
            return page(app.slug() + " settings", h);
        }
    }

    @PostMapping(value = "/apps/{slug}/installations/new", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<Void> install(@PathVariable String slug, @RequestParam MultiValueMap<String, String> form) {
        checkSlug(slug);
        String owner = form.getFirst("account");
        if (owner == null || !server.owners().contains(owner)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "unknown account");
        String selection = "all".equals(form.getFirst("selection")) ? "all" : "selected";
        List<String> available = server.bareRepos(owner);
        List<String> chosen = form.getOrDefault("repo", List.of()).stream().filter(available::contains).distinct().toList();

        List<Map<String, Object>> webhooks = new ArrayList<>();
        long id;
        boolean created;
        synchronized (server) {
            State s = server.load();
            Installation inst = s.installations.stream().filter(i -> i.account.equals(owner)).findFirst().orElse(null);
            created = inst == null;
            List<String> before = created ? List.of() : server.installationRepos(inst);
            if (created) {
                inst = new Installation();
                inst.id = s.nextInstallationId++;
                inst.account = owner;
                inst.accountId = Math.abs((long) owner.hashCode());
                inst.createdAt = Instant.now().toString();
                s.installations.add(inst);
            }
            inst.selection = selection;
            inst.repos = new ArrayList<>(selection.equals("all") ? List.of() : chosen);
            List<String> after = server.installationRepos(inst);
            id = inst.id;
            if (created) {
                webhooks.add(event("installation", Map.of("action", "created", "installation", installationJson(inst),
                        "repositories", after.stream().map(r -> shortRepo(s, r)).toList(), "sender", Map.of("login", owner))));
            } else {
                List<String> added = after.stream().filter(r -> !before.contains(r)).toList();
                List<String> removed = before.stream().filter(r -> !after.contains(r)).toList();
                if (!added.isEmpty() || !removed.isEmpty()) {
                    webhooks.add(event("installation_repositories", Map.of("action", added.isEmpty() ? "removed" : "added",
                            "installation", installationJson(inst), "repository_selection", inst.selection,
                            "repositories_added", added.stream().map(r -> shortRepo(s, r)).toList(),
                            "repositories_removed", removed.stream().map(r -> shortRepo(s, r)).toList())));
                }
            }
            server.save(s);
        }
        webhooks.forEach(this::deliver);
        String back = props.publicUrl() + "/github?installation_id=" + id + "&setup_action=" + (created ? "install" : "update");
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(back)).build();
    }

    @PostMapping("/settings/installations/{id}/delete")
    public ResponseEntity<Void> uninstall(@PathVariable long id) {
        Map<String, Object> webhook;
        synchronized (server) {
            State s = server.load();
            Installation inst = find(s, id);
            s.installations.remove(inst);
            server.issued.values().removeIf(t -> t.installationId() == id);
            webhook = event("installation", Map.of("action", "deleted", "installation", installationJson(inst)));
            server.save(s);
        }
        deliver(webhook);
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(props.publicUrl() + "/github")).build();
    }

    /** Demo control: tell PatchProof that the default branch of a repository moved (after a local git push). */
    @PostMapping("/demo/push")
    public Map<String, Object> push(@RequestBody JsonNode req) {
        String full = req.path("repository").asString("");
        int slash = full.indexOf('/');
        if (slash < 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        String repo = server.validRepo(full.substring(0, slash), full.substring(slash + 1));
        String branch = req.path("branch").asString("main");
        String after = server.resolve(repo, branch);
        if (after == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "branch not found");
        Map<String, Object> webhook;
        synchronized (server) {
            State s = server.load();
            Installation inst = s.installations.stream().filter(i -> server.installationRepos(i).contains(repo)).findFirst()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "the app is not installed on " + repo));
            Map<String, Object> repository = new LinkedHashMap<>(repoJson(s, repo));
            repository.put("master_branch", branch);
            webhook = event("push", Map.of("ref", "refs/heads/" + branch, "before", req.path("before").asString("0".repeat(40)),
                    "after", after, "deleted", false, "repository", repository,
                    "installation", Map.of("id", inst.id), "pusher", Map.of("name", inst.account)));
            server.save(s);
        }
        int status = deliver(webhook);
        return Map.of("delivered", status, "after", after);
    }

    // --- creating an app from a manifest (one-click setup) ----------------------------------------------------------

    /** github.com/settings/apps/new: the page a manifest is posted to. Shows what will be created and asks to confirm. */
    @PostMapping(value = {"/settings/apps/new", "/organizations/{org}/settings/apps/new"},
            consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE, produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> newAppPage(@PathVariable(required = false) String org,
                                             @RequestParam(defaultValue = "") String state,
                                             @RequestParam MultiValueMap<String, String> form) {
        JsonNode manifest = manifest(form.getFirst("manifest"));
        StringBuilder perms = new StringBuilder();
        manifest.path("default_permissions").properties().forEach(e ->
                perms.append("<li>").append(esc(e.getKey())).append(": ").append(esc(e.getValue().asString())).append("</li>"));
        boolean hook = manifest.path("hook_attributes").path("active").asBoolean(false);
        String body = "<h1>Create GitHub App" + (org == null ? "" : " for " + esc(org)) + "</h1><p class=muted>Mock GitHub. "
                + "PatchProof sent this app's settings as a manifest. Creating it hands PatchProof the app's ID, "
                + "private key, OAuth client and webhook secret.</p>"
                + "<form class=box method=post action=\"" + esc(server.webUrl()) + "/settings/apps/new/confirm\">"
                + "<input type=hidden name=manifest value=\"" + esc(form.getFirst("manifest")) + "\">"
                + "<input type=hidden name=state value=\"" + esc(state) + "\">"
                + (org == null
                    ? "<p><label>Signed in as (GitHub username)<br><input name=owner value=\"demo-operator\" required pattern=\"[A-Za-z0-9-]{1,39}\"></label></p>"
                    : "<input type=hidden name=org value=\"" + esc(org) + "\">")
                + "<p><label>GitHub App name<br><input name=name value=\"" + esc(manifest.path("name").asString("")) + "\" required></label></p>"
                + "<p class=muted>Homepage: " + esc(manifest.path("url").asString("")) + "<br>Webhook: "
                + (hook ? esc(manifest.path("hook_attributes").path("url").asString("")) : "off") + "</p>"
                + "<p>Repository permissions:</p><ul>" + perms + "</ul>"
                + "<p><button type=submit>Create GitHub App</button></p></form>";
        return page("Create GitHub App", body);
    }

    @PostMapping(value = "/settings/apps/new/confirm", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<Void> createApp(@RequestParam MultiValueMap<String, String> form) throws Exception {
        JsonNode manifest = manifest(form.getFirst("manifest"));
        String org = form.getFirst("org");
        String owner = org != null ? org : form.getFirst("owner");
        String name = form.getFirst("name") == null ? "" : form.getFirst("name").strip();
        if (owner == null || !owner.matches("[A-Za-z0-9-]{1,39}") || name.isEmpty() || name.length() > 34) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "Name and owner are required");
        }
        String redirect = manifest.path("redirect_url").asString("");
        if (!(redirect.startsWith("http://localhost:") || redirect.startsWith("http://127.0.0.1:"))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "redirect_url must be a local URL in the mock");
        }
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair pair = gen.generateKeyPair();
        String pem = "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(pair.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
        boolean hook = manifest.path("hook_attributes").path("active").asBoolean(false);

        CreatedApp app = new CreatedApp();
        app.id = String.valueOf(700000 + RANDOM.nextInt(99999));
        app.slug = name.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        app.name = name;
        app.owner = owner;
        app.ownerType = org != null ? "Organization" : "User";
        app.clientId = "Iv23mock" + random(6);
        app.clientSecret = random(20);
        app.webhookSecret = hook ? random(20) : null;
        app.publicKey = Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
        app.createdAt = Instant.now().toString();
        synchronized (server) {
            State s = server.load();
            s.createdApp = app;
            server.save(s);
        }

        Map<String, Object> conversion = new LinkedHashMap<>();
        conversion.put("id", Long.parseLong(app.id));
        conversion.put("slug", app.slug);
        conversion.put("name", app.name);
        conversion.put("owner", Map.of("login", owner, "type", app.ownerType));
        conversion.put("html_url", server.webUrl() + "/apps/" + app.slug);
        conversion.put("client_id", app.clientId);
        conversion.put("client_secret", app.clientSecret);
        conversion.put("webhook_secret", app.webhookSecret);
        conversion.put("pem", pem);
        conversion.put("permissions", manifest.path("default_permissions"));
        conversion.put("events", manifest.path("default_events"));
        conversion.put("created_at", app.createdAt);
        String code = random(10);
        conversions.put(code, new Conversion(conversion, Instant.now().plus(Duration.ofHours(1))));
        log.info("Mock GitHub created the app {} ({}) for {}", app.slug, app.id, owner);
        String target = redirect + (redirect.contains("?") ? "&" : "?") + "code=" + enc(code)
                + "&state=" + enc(form.getFirst("state") == null ? "" : form.getFirst("state"));
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(target)).build();
    }

    /** POST /app-manifests/{code}/conversions: no authentication; the code works once, within an hour. */
    @PostMapping("/api/app-manifests/{code}/conversions")
    public ResponseEntity<Map<String, Object>> convert(@PathVariable String code) {
        Conversion c = conversions.remove(code);
        if (c == null || c.expiresAt().isBefore(Instant.now())) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Not Found");
        return ResponseEntity.status(HttpStatus.CREATED).body(c.body());
    }

    private JsonNode manifest(String raw) {
        if (raw == null || raw.isBlank()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "manifest is required");
        try {
            JsonNode m = json.readTree(raw);
            if (!m.hasNonNull("url")) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "url wasn't supplied");
            return m;
        } catch (ResponseStatusException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "manifest is not valid JSON");
        }
    }

    // --- helpers --------------------------------------------------------------------------------------------------

    private String selectionForm(String owner, Installation existing) {
        Identity app = app();
        List<String> repos = server.bareRepos(owner);
        boolean all = existing != null && existing.selection.equals("all");
        Set<String> chosen = existing == null ? Set.of() : new LinkedHashSet<>(server.installationRepos(existing));
        StringBuilder h = new StringBuilder("<form class=box method=post action=\"" + esc(server.webUrl()) + "/apps/"
                + esc(app.slug()) + "/installations/new\"><input type=hidden name=account value=\"" + esc(owner) + "\">");
        h.append("<h2>").append(esc(owner)).append(existing == null ? "" : " <span class=muted>(installed)</span>").append("</h2>");
        h.append("<p><label><input type=radio name=selection value=all").append(all ? " checked" : "")
                .append("> All repositories</label><br><span class=muted>Also covers repositories created later.</span></p>");
        h.append("<p><label><input type=radio name=selection value=selected").append(all ? "" : " checked")
                .append("> Only select repositories</label></p><ul class=repos>");
        for (String r : repos) {
            h.append("<li><label><input type=checkbox name=repo value=\"").append(esc(r)).append("\"")
                    .append(chosen.contains(r) && !all ? " checked" : "").append("> ").append(esc(r)).append("</label></li>");
        }
        h.append("</ul><p class=muted>Permissions requested: contents (read and write), pull requests (read and write), "
                + "commit statuses (read and write), metadata (read).</p><button type=submit>")
                .append(existing == null ? "Install" : "Save").append("</button></form>");
        return h.toString();
    }

    private Map<String, Object> installationJson(Installation inst) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", inst.id);
        m.put("account", Map.of("login", inst.account, "id", inst.accountId, "type", inst.accountType));
        m.put("repository_selection", inst.selection);
        Identity app = app();
        m.put("app_slug", app == null ? null : app.slug());
        m.put("suspended_at", null);
        m.put("created_at", inst.createdAt);
        return m;
    }

    private Map<String, Object> repoJson(State s, String full) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", repoId(s, full));
        m.put("name", full.substring(full.indexOf('/') + 1));
        m.put("full_name", full);
        m.put("private", true);
        m.put("archived", false);
        m.put("default_branch", defaultBranch(full));
        m.put("clone_url", "file://" + server.gitRoot().resolve(full + ".git"));
        m.put("owner", Map.of("login", full.substring(0, full.indexOf('/'))));
        return m;
    }

    private Map<String, Object> shortRepo(State s, String full) {
        return Map.of("id", repoId(s, full), "name", full.substring(full.indexOf('/') + 1), "full_name", full, "private", true);
    }

    private static long repoId(State s, String full) {
        return s.repoIds.computeIfAbsent(full, k -> s.nextRepoId++);
    }

    private String defaultBranch(String full) {
        String head = server.git(full, "symbolic-ref", "--short", "HEAD");
        return head == null || head.isBlank() ? "main" : head.strip();
    }

    private static Installation find(State s, long id) {
        return s.installations.stream().filter(i -> i.id == id).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Not Found"));
    }

    private static <T> List<T> slice(List<T> all, int page, int perPage) {
        int size = Math.max(1, Math.min(perPage, 100));
        int from = Math.max(0, (page - 1) * size);
        return from >= all.size() ? List.of() : all.subList(from, Math.min(all.size(), from + size));
    }

    private Map<String, Object> event(String name, Map<String, Object> payload) {
        return Map.of("event", name, "payload", payload);
    }

    /** Sends a signed webhook to PatchProof, like GitHub's delivery service. Returns the HTTP status. */
    @SuppressWarnings("unchecked")
    private int deliver(Map<String, Object> webhook) {
        String port = env.getProperty("local.server.port", env.getProperty("server.port", "8085"));
        byte[] body = json.writeValueAsBytes(webhook.get("payload"));
        String event = (String) webhook.get("event");
        Identity app = app();
        if (app == null || app.webhookSecret() == null || app.webhookSecret().isBlank()) {
            log.info("Mock GitHub did not send the {} webhook: the app has no active webhook", event);
            return 0;
        }
        try {
            var res = http.post().uri("http://localhost:" + port + "/api/github/webhook")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("User-Agent", "GitHub-Hookshot/mock")
                    .header("X-GitHub-Event", event)
                    .header("X-GitHub-Delivery", UUID.randomUUID().toString())
                    .header("X-Hub-Signature-256", WebhookSignature.sign(app.webhookSecret(), body))
                    .body(body).retrieve().toBodilessEntity();
            log.info("Mock GitHub delivered {} webhook: {}", event, res.getStatusCode());
            return res.getStatusCode().value();
        } catch (RuntimeException e) {
            log.warn("Mock GitHub could not deliver {} webhook: {}", event, e.getMessage());
            return 0;
        }
    }

    private void verifyJwt(String auth) {
        if (auth == null || !auth.startsWith("Bearer ")) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "A JSON web token could not be decoded");
        String[] parts = auth.substring(7).split("\\.");
        if (parts.length != 3) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "A JSON web token could not be decoded");
        Identity app = app();
        if (app == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Integration not found");
        try {
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(publicKey(app));
            verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            if (!verifier.verify(Base64.getUrlDecoder().decode(parts[2]))) throw new SecurityException("signature");
            JsonNode claims = json.readTree(Base64.getUrlDecoder().decode(parts[1]));
            long now = Instant.now().getEpochSecond();
            if (!String.valueOf(app.id()).equals(claims.path("iss").asString())
                    || claims.path("exp").asLong() < now || claims.path("exp").asLong() - claims.path("iat").asLong() > 660) {
                throw new SecurityException("claims");
            }
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "'Expiration time' claim ('exp') or signature is invalid");
        }
    }

    private Issued installationToken(String auth) {
        Issued t = auth == null || !auth.startsWith("Bearer ") ? null : server.issued.get(auth.substring(7));
        if (t == null || t.expiresAt().isBefore(Instant.now())) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Bad credentials");
        return t;
    }

    private String userLogin(String auth) {
        String login = auth == null || !auth.startsWith("Bearer ") ? null : userTokens.get(auth.substring(7));
        if (login == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Bad credentials");
        return login;
    }

    private void checkClient(String clientId, String redirectUri) {
        Identity app = app();
        if (app == null || !app.signInConfigured() || !app.clientId().equals(clientId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "unknown client_id");
        }
        if (redirectUri == null || !(redirectUri.startsWith("http://localhost:") || redirectUri.startsWith("http://127.0.0.1:"))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "redirect_uri must be a local URL in the mock");
        }
    }

    private Identity checkSlug(String slug) {
        Identity app = app();
        if (app == null || app.slug() == null || !app.slug().equals(slug)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return app;
    }

    private Identity app() {
        PatchProofProperties.App configured = props.github().app();
        if (configured.configured()) {
            return new Identity(configured.id(), configured.slug(), configured.clientId(), configured.clientSecret(),
                    configured.webhookSecret(), null);
        }
        synchronized (server) {
            CreatedApp c = server.load().createdApp;
            return c == null ? null : new Identity(c.id, c.slug, c.clientId, c.clientSecret, c.webhookSecret, c.publicKey);
        }
    }

    private PublicKey publicKey(Identity app) throws Exception {
        if (app.publicKey() != null) {
            return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(app.publicKey())));
        }
        String path = props.github().app().privateKeyPath();
        return GitHubAppAuth.publicKeyOf(GitHubAppAuth.loadKey(Files.readString(Path.of(path))));
    }

    /** Creates the demo app's private key on first start (never committed; lives in the git-ignored work dir). */
    private void ensureDemoKey() {
        PatchProofProperties.App app = props.github().app();
        if (app.id() == null || app.id().isBlank() || app.privateKeyPath() == null || app.privateKeyPath().isBlank()) return;
        Path key = Path.of(app.privateKeyPath());
        if (Files.exists(key)) return;
        try {
            Files.createDirectories(key.toAbsolutePath().getParent());
            var gen = KeyPairGenerator.getInstance("RSA");
            gen.initialize(2048);
            String pem = "-----BEGIN PRIVATE KEY-----\n"
                    + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(gen.generateKeyPair().getPrivate().getEncoded())
                    + "\n-----END PRIVATE KEY-----\n";
            Files.writeString(key, pem);
            try {
                Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                // non-POSIX file system
            }
            log.info("Created the demo GitHub App private key at {}", key.toAbsolutePath());
        } catch (Exception e) {
            throw new IllegalStateException("cannot create the demo GitHub App key at " + key, e);
        }
    }

    private static String random(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
