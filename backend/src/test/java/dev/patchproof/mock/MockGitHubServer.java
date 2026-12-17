package dev.patchproof.mock;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.report.Markdown;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.HtmlUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * A small stand-in for GitHub used by the local demo: the subset of REST (pulls, commit statuses) and GraphQL
 * (draft state) PatchProof calls, over bare git repositories on disk, plus HTML pages to look at the PRs.
 * State is kept in a JSON file next to the repositories so it survives restarts.
 */
@RestController
@RequestMapping("/mock-github")
@ConditionalOnProperty(prefix = "patchproof.mock.github", name = "enabled", havingValue = "true")
public class MockGitHubServer {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.-]+");
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{40}");

    private final Path gitRoot;
    private final Path stateFile;
    private final String token;
    private final String webUrl;
    private final ObjectMapper json;

    /** The mock's whole state. */
    public static final class State {
        public int nextNumber = 1;
        public List<Pr> pulls = new ArrayList<>();
        public List<Status> statuses = new ArrayList<>();
        public long nextInstallationId = 1001;
        public List<Installation> installations = new ArrayList<>();
        public long nextRepoId = 5001;
        public Map<String, Long> repoIds = new LinkedHashMap<>();
        public CreatedApp createdApp;   // the app made through the manifest flow (one-click setup), if any
    }

    /** A GitHub App created from a manifest. GitHub keeps only the public half of its key. */
    public static final class CreatedApp {
        public String id;
        public String slug;
        public String name;
        public String owner;
        public String ownerType;
        public String clientId;
        public String clientSecret;
        public String webhookSecret;
        public String publicKey;        // X.509, base64
        public String createdAt;
    }

    /** A GitHub App installation on one account (owner directory under the git root). */
    public static final class Installation {
        public long id;
        public String account;
        public long accountId;
        public String accountType = "User";
        public String selection = "selected";   // all | selected
        public List<String> repos = new ArrayList<>();
        public String createdAt;
    }

    /** An installation token issued by the mock; repos null = every repository of the installation. */
    record Issued(long installationId, java.util.Set<String> repos, Instant expiresAt) {}

    final Map<String, Issued> issued = new java.util.concurrent.ConcurrentHashMap<>();

    public static final class Pr {
        public String repo;
        public int number;
        public String nodeId;
        public String title;
        public String body;
        public String head;
        public String base;
        public String baseSha;
        public boolean draft;
        public String state = "open";
        public String createdAt;
        public String updatedAt;
    }

    public static final class Status {
        public String repo;
        public String sha;
        public String state;
        public String context;
        public String description;
        public String targetUrl;
        public String createdAt;
    }

    public MockGitHubServer(PatchProofProperties props, MockProperties mock, ObjectMapper json) {
        this.gitRoot = Path.of(mock.github().gitRoot()).toAbsolutePath().normalize();
        this.stateFile = gitRoot.resolve("mock-github.json");
        this.token = props.github().token();
        this.webUrl = props.github().webUrl();
        this.json = json;
    }

    // --- REST -------------------------------------------------------------------------------------------------

    @GetMapping("/api/repos/{owner}/{name}/pulls")
    public synchronized List<Map<String, Object>> list(@PathVariable String owner, @PathVariable String name,
                                                       @RequestParam(defaultValue = "open") String state,
                                                       @RequestParam(required = false) String head,
                                                       @RequestHeader(value = "Authorization", required = false) String auth) {
        String repo = repo(owner, name, auth);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Pr pr : load().pulls) {
            if (!pr.repo.equals(repo)) continue;
            if (!state.equals("all") && !pr.state.equals(state)) continue;
            if (head != null && !(owner + ":" + pr.head).equals(head)) continue;
            out.add(view(pr));
        }
        return out;
    }

    @PostMapping("/api/repos/{owner}/{name}/pulls")
    public synchronized ResponseEntity<Map<String, Object>> create(@PathVariable String owner, @PathVariable String name,
                                                                   @RequestBody JsonNode req,
                                                                   @RequestHeader(value = "Authorization", required = false) String auth) {
        String repo = repo(owner, name, auth);
        State s = load();
        String head = req.path("head").asString("");
        String base = req.path("base").asString("main");
        if (resolve(repo, head) == null) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "head branch not found");
        if (resolve(repo, base) == null) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "base branch not found");
        if (s.pulls.stream().anyMatch(p -> p.repo.equals(repo) && p.head.equals(head) && p.state.equals("open"))) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "A pull request already exists for " + head);
        }
        Pr pr = new Pr();
        pr.repo = repo;
        pr.number = s.nextNumber++;
        pr.nodeId = "PR_mock_" + repo.replace('/', '_') + "_" + pr.number;
        pr.title = req.path("title").asString("");
        pr.body = req.path("body").asString("");
        pr.head = head;
        pr.base = base;
        pr.baseSha = resolve(repo, base);
        pr.draft = req.path("draft").asBoolean(false);
        pr.createdAt = pr.updatedAt = Instant.now().toString();
        s.pulls.add(pr);
        save(s);
        return ResponseEntity.status(HttpStatus.CREATED).body(view(pr));
    }

    @PatchMapping("/api/repos/{owner}/{name}/pulls/{number}")
    public synchronized Map<String, Object> update(@PathVariable String owner, @PathVariable String name,
                                                   @PathVariable int number, @RequestBody JsonNode req,
                                                   @RequestHeader(value = "Authorization", required = false) String auth) {
        String repo = repo(owner, name, auth);
        State s = load();
        Pr pr = find(s, repo, number);
        if (req.has("title")) pr.title = req.get("title").asString();
        if (req.has("body")) pr.body = req.get("body").asString();
        if (req.has("state")) pr.state = req.get("state").asString();
        pr.updatedAt = Instant.now().toString();
        save(s);
        return view(pr);
    }

    @PostMapping("/api/repos/{owner}/{name}/statuses/{sha}")
    public synchronized ResponseEntity<Map<String, Object>> status(@PathVariable String owner, @PathVariable String name,
                                                                   @PathVariable String sha, @RequestBody JsonNode req,
                                                                   @RequestHeader(value = "Authorization", required = false) String auth) {
        String repo = repo(owner, name, auth);
        if (!SHA.matcher(sha).matches()) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT);
        State s = load();
        Status st = new Status();
        st.repo = repo;
        st.sha = sha;
        st.state = req.path("state").asString("pending");
        st.context = req.path("context").asString("default");
        st.description = req.path("description").asString("");
        st.targetUrl = req.path("target_url").asString(null);
        st.createdAt = Instant.now().toString();
        s.statuses.add(st);
        save(s);
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("state", st.state, "context", st.context));
    }

    /** Only the two draft mutations PatchProof uses. */
    @PostMapping("/api/graphql")
    public synchronized Map<String, Object> graphql(@RequestBody JsonNode req,
                                                    @RequestHeader(value = "Authorization", required = false) String auth) {
        String query = req.path("query").asString("");
        String id = req.path("variables").path("id").asString("");
        boolean toDraft = query.contains("convertPullRequestToDraft");
        if (!toDraft && !query.contains("markPullRequestReadyForReview")) {
            return Map.of("errors", List.of(Map.of("message", "unsupported operation in mock")));
        }
        State s = load();
        Pr pr = s.pulls.stream().filter(p -> p.nodeId.equals(id)).findFirst().orElse(null);
        if (pr == null) return Map.of("errors", List.of(Map.of("message", "Could not resolve to a node with the global id")));
        checkAuth(auth, pr.repo);
        pr.draft = toDraft;
        pr.updatedAt = Instant.now().toString();
        save(s);
        String field = toDraft ? "convertPullRequestToDraft" : "markPullRequestReadyForReview";
        return Map.of("data", Map.of(field, Map.of("pullRequest", Map.of("isDraft", pr.draft))));
    }

    // --- HTML -------------------------------------------------------------------------------------------------

    @GetMapping(value = {"", "/"}, produces = MediaType.TEXT_HTML_VALUE)
    public synchronized ResponseEntity<String> index() {
        StringBuilder h = new StringBuilder("<h1>Mock GitHub</h1><p class=muted>Local stand-in used by the PatchProof demo. "
                + "Repositories live in <code>" + esc(gitRoot.toString()) + "</code>.</p><table><tr><th>Repository</th>"
                + "<th>#</th><th>Title</th><th>State</th><th>Updated</th></tr>");
        List<Pr> pulls = new ArrayList<>(load().pulls);
        pulls.sort((a, b) -> b.updatedAt.compareTo(a.updatedAt));
        for (Pr pr : pulls) {
            h.append("<tr><td>").append(esc(pr.repo)).append("</td><td><a href=\"").append(esc(prUrl(pr))).append("\">#")
                    .append(pr.number).append("</a></td><td>").append(esc(pr.title)).append("</td><td>")
                    .append(badge(pr)).append("</td><td>").append(esc(pr.updatedAt.substring(0, 16).replace('T', ' ')))
                    .append("</td></tr>");
        }
        if (pulls.isEmpty()) h.append("<tr><td colspan=5 class=muted>No pull requests yet.</td></tr>");
        return page("Mock GitHub", h.append("</table>").toString());
    }

    @GetMapping(value = "/{owner}/{name}/pull/{number}", produces = MediaType.TEXT_HTML_VALUE)
    public synchronized ResponseEntity<String> pullPage(@PathVariable String owner, @PathVariable String name,
                                                        @PathVariable int number) {
        String repo = validRepo(owner, name);
        State s = load();
        Pr pr = find(s, repo, number);
        String headSha = resolve(repo, pr.head);
        StringBuilder h = new StringBuilder();
        h.append("<p><a href=\"").append(esc(webUrl)).append("\">← all pull requests</a></p>");
        h.append("<h1>").append(esc(pr.title)).append(" <span class=muted>#").append(pr.number).append("</span></h1>");
        h.append("<p>").append(badge(pr)).append(" <code>").append(esc(pr.head)).append("</code> → <code>")
                .append(esc(pr.base)).append("</code> in <b>").append(esc(repo)).append("</b> · head <code>")
                .append(headSha == null ? "?" : headSha.substring(0, 12)).append("</code></p>");

        h.append("<div class=checks><b>Checks on the head commit</b>");
        List<Status> checks = s.statuses.stream().filter(st -> st.repo.equals(repo) && st.sha.equals(headSha)).toList();
        Map<String, Status> latest = new LinkedHashMap<>();
        checks.forEach(st -> latest.put(st.context, st));
        if (latest.isEmpty()) h.append("<p class=muted>No status reported for this commit.</p>");
        for (Status st : latest.values()) {
            h.append("<p><span class=\"st ").append(esc(st.state)).append("\">").append(esc(st.state)).append("</span> <code>")
                    .append(esc(st.context)).append("</code> ").append(esc(st.description));
            if (st.targetUrl != null && st.targetUrl.startsWith("http")) {
                h.append(" · <a href=\"").append(esc(st.targetUrl)).append("\">details</a>");
            }
            h.append("</p>");
        }
        h.append("</div>");
        h.append("<article>").append(Markdown.toHtml(pr.body)).append("</article>");
        h.append("<h2>Files changed</h2><pre class=diff>");
        String diff = pr.baseSha != null && headSha != null ? git(repo, "diff", pr.baseSha + ".." + headSha) : null;
        for (String line : (diff == null ? "(diff unavailable)" : diff).split("\n", -1)) {
            String cls = line.startsWith("+") && !line.startsWith("+++") ? "add"
                    : line.startsWith("-") && !line.startsWith("---") ? "del" : line.startsWith("@@") ? "hunk" : "";
            h.append("<span class=\"").append(cls).append("\">").append(esc(line)).append("</span>\n");
        }
        h.append("</pre>");
        return page(pr.title, h.toString());
    }

    // --- helpers ----------------------------------------------------------------------------------------------

    private Map<String, Object> view(Pr pr) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("number", pr.number);
        m.put("node_id", pr.nodeId);
        m.put("html_url", prUrl(pr));
        m.put("state", pr.state);
        m.put("draft", pr.draft);
        m.put("title", pr.title);
        m.put("head", Map.of("ref", pr.head, "sha", String.valueOf(resolve(pr.repo, pr.head))));
        m.put("base", Map.of("ref", pr.base));
        return m;
    }

    private String prUrl(Pr pr) {
        return webUrl + "/" + pr.repo + "/pull/" + pr.number;
    }

    private String repo(String owner, String name, String auth) {
        String repo = validRepo(owner, name);
        checkAuth(auth, repo);
        return repo;
    }

    String validRepo(String owner, String name) {
        if (!NAME.matcher(owner).matches() || !NAME.matcher(name).matches() || owner.startsWith(".") || name.startsWith(".")) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        if (!Files.isDirectory(gitRoot.resolve(owner).resolve(name + ".git"))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Not Found");
        }
        return owner + "/" + name;
    }

    /** Accepts the configured static token, or an unexpired installation token that covers the repository. */
    void checkAuth(String auth, String repo) {
        if (auth == null || !auth.startsWith("Bearer ")) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Bad credentials");
        String presented = auth.substring(7);
        if (token != null && MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), presented.getBytes(StandardCharsets.UTF_8))) {
            return;
        }
        Issued t = issued.get(presented);
        if (t == null || t.expiresAt().isBefore(Instant.now())) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Bad credentials");
        Installation inst = load().installations.stream().filter(i -> i.id == t.installationId()).findFirst().orElse(null);
        if (inst == null || !installationRepos(inst).contains(repo) || (t.repos() != null && !t.repos().contains(repo))) {
            // GitHub answers 404 for repositories a token cannot see.
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Not Found");
        }
    }

    /** The repositories an installation covers right now. */
    List<String> installationRepos(Installation inst) {
        List<String> all = bareRepos(inst.account);
        return inst.selection.equals("all") ? all : inst.repos.stream().filter(all::contains).toList();
    }

    /** owner/name of every bare repository under one owner directory. */
    List<String> bareRepos(String owner) {
        Path dir = gitRoot.resolve(owner);
        if (!NAME.matcher(owner).matches() || !Files.isDirectory(dir)) return List.of();
        try (var list = Files.list(dir)) {
            return list.filter(p -> p.getFileName().toString().endsWith(".git") && Files.isDirectory(p))
                    .map(p -> owner + "/" + p.getFileName().toString().replaceFirst("\\.git$", "")).sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    List<String> owners() {
        if (!Files.isDirectory(gitRoot)) return List.of();
        try (var list = Files.list(gitRoot)) {
            return list.filter(Files::isDirectory).map(p -> p.getFileName().toString())
                    .filter(n -> NAME.matcher(n).matches() && !n.startsWith(".")).sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    Path gitRoot() {
        return gitRoot;
    }

    String webUrl() {
        return webUrl;
    }

    private static Pr find(State s, String repo, int number) {
        return s.pulls.stream().filter(p -> p.repo.equals(repo) && p.number == number).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    String resolve(String repo, String branch) {
        if (branch == null || !branch.matches("[A-Za-z0-9_./-]+") || branch.contains("..")) return null;
        String out = git(repo, "rev-parse", "--verify", "--quiet", "refs/heads/" + branch);
        return out == null ? null : out.strip();
    }

    String git(String repo, String... args) {
        List<String> cmd = new ArrayList<>(List.of("git", "--git-dir", gitRoot.resolve(repo + ".git").toString()));
        cmd.addAll(List.of(args));
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(false).start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = p.getInputStream()) {
                in.transferTo(out);
            }
            if (!p.waitFor(20, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            return p.exitValue() == 0 ? out.toString(StandardCharsets.UTF_8) : null;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    State load() {
        try {
            return Files.exists(stateFile) ? json.readValue(stateFile.toFile(), State.class) : new State();
        } catch (RuntimeException e) {
            throw new IllegalStateException("cannot read " + stateFile, e);
        }
    }

    void save(State s) {
        try {
            Files.createDirectories(gitRoot);
            Path tmp = stateFile.resolveSibling("mock-github.json.tmp");
            json.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), s);
            Files.move(tmp, stateFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new IllegalStateException("cannot write " + stateFile, e);
        }
    }

    private static String badge(Pr pr) {
        String label = !pr.state.equals("open") ? pr.state : pr.draft ? "Draft" : "Open";
        String cls = !pr.state.equals("open") ? "closed" : pr.draft ? "draft" : "open";
        return "<span class=\"badge " + cls + "\">" + label + "</span>";
    }

    static String esc(String s) {
        return s == null ? "" : HtmlUtils.htmlEscape(s, "UTF-8");
    }

    static ResponseEntity<String> page(String title, String body) {
        String html = """
                <!doctype html><html lang=en><head><meta charset=utf-8>
                <meta name=viewport content="width=device-width,initial-scale=1"><title>%s · Mock GitHub</title><style>
                body{font:15px/1.5 -apple-system,Segoe UI,Helvetica,Arial,sans-serif;color:#1f2328;max-width:980px;margin:0 auto;padding:16px 20px 60px}
                a{color:#0969da}code{font:13px ui-monospace,SFMono-Regular,Menlo,monospace;background:#f6f8fa;padding:1px 4px;border-radius:4px}
                .muted{color:#59636e;font-weight:400}h1{font-size:26px;margin:8px 0}h2,h3{border-bottom:1px solid #d1d9e0;padding-bottom:4px}
                table{border-collapse:collapse;width:100%%;font-size:14px;display:block;overflow-x:auto}th,td{border:1px solid #d1d9e0;padding:6px 10px;text-align:left;vertical-align:top}
                th{background:#f6f8fa}.badge{display:inline-block;padding:2px 10px;border-radius:999px;color:#fff;font-size:13px;font-weight:600}
                .badge.open{background:#1a7f37}.badge.draft{background:#59636e}.badge.closed{background:#8250df}
                .checks{border:1px solid #d1d9e0;border-radius:6px;padding:10px 14px;margin:14px 0;background:#f6f8fa}.checks p{margin:6px 0}
                .st{font-weight:600;text-transform:uppercase;font-size:12px}.st.success{color:#1a7f37}.st.failure,.st.error{color:#d1242f}.st.pending{color:#9a6700}
                article{border:1px solid #d1d9e0;border-radius:6px;padding:4px 18px;overflow-x:auto}blockquote{color:#59636e;border-left:4px solid #d1d9e0;margin:0;padding:0 12px}
                pre{background:#f6f8fa;padding:12px;border-radius:6px;overflow-x:auto;font:12.5px/1.45 ui-monospace,Menlo,monospace}
                button{font:inherit;padding:6px 16px;border-radius:6px;border:1px solid #1f883d;background:#1f883d;color:#fff;font-weight:600;cursor:pointer;min-height:36px}
                button.danger{background:#fff;color:#d1242f;border-color:#d1242f}input[name=login]{font:inherit;padding:6px 8px;border:1px solid #d1d9e0;border-radius:6px;min-height:36px}
                .box{border:1px solid #d1d9e0;border-radius:6px;padding:2px 18px 16px;margin:14px 0}.repos{list-style:none;padding-left:24px;margin:0 0 10px}.repos li{margin:4px 0}
                .diff .add{background:#dafbe1;display:inline-block;min-width:100%%}.diff .del{background:#ffebe9;display:inline-block;min-width:100%%}.diff .hunk{color:#0969da}
                </style></head><body>%s</body></html>""".formatted(esc(title), body);
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML)
                .header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; img-src https:")
                .body(html);
    }
}
