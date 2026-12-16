package dev.patchproof.demo;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import tools.jackson.databind.JsonNode;

/**
 * GitHub Actions for the local demo: really runs a workflow file of a demo repository, one job with "run" steps,
 * on this machine. It knows just enough to execute the starter workflow unchanged: workflow_dispatch inputs, env,
 * "if: always()", actions/checkout and actions/upload-artifact. Other actions are skipped. Demo profile only.
 */
@RestController
@RequestMapping("/mock-github")
@ConditionalOnProperty(prefix = "patchproof.demo.mock-github", name = "enabled", havingValue = "true")
public class MockGitHubActions {

    private static final Pattern INPUT = Pattern.compile("\\$\\{\\{\\s*inputs\\.([A-Za-z0-9_]+)\\s*}}");
    private static final Pattern EXPRESSION = Pattern.compile("\\$\\{\\{.*?}}");

    private static final class Step {
        final String name;
        volatile String conclusion;

        Step(String name) {
            this.name = name;
        }
    }

    private static final class Run {
        long id;
        String repo;
        String title;
        volatile String conclusion;
        volatile boolean cancelled;
        volatile Process process;
        final List<Step> steps = new java.util.concurrent.CopyOnWriteArrayList<>();
        final StringBuffer log = new StringBuffer();
        final Map<String, byte[]> artifacts = new ConcurrentHashMap<>();
    }

    private final MockGitHubServer server;
    private final AtomicLong ids = new AtomicLong(System.currentTimeMillis() / 1000);
    private final Map<Long, Run> runs = new ConcurrentHashMap<>();

    public MockGitHubActions(MockGitHubServer server) {
        this.server = server;
    }

    @PostMapping("/api/repos/{owner}/{name}/actions/workflows/{file}/dispatches")
    public Map<String, Object> dispatch(@PathVariable String owner, @PathVariable String name, @PathVariable String file,
                                        @RequestBody JsonNode req, @RequestHeader(value = "Authorization", required = false) String auth) {
        String repo = repo(owner, name, auth);
        String commit = server.resolve(repo, req.path("ref").asString(""));
        if (commit == null) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "No ref found for: " + req.path("ref").asString(""));
        String source = file.matches("[A-Za-z0-9._-]+") ? server.git(repo, "show", commit + ":.github/workflows/" + file) : null;
        if (source == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Not Found");
        Map<?, ?> workflow = new Yaml(new SafeConstructor(new LoaderOptions())).load(source);
        Object on = workflow.containsKey("on") ? workflow.get("on") : workflow.get(Boolean.TRUE);   // YAML 1.1 reads "on" as true
        Map<?, ?> declared = map(map(map(on).get("workflow_dispatch")).get("inputs"));
        Map<String, String> inputs = new LinkedHashMap<>();
        req.path("inputs").properties().forEach(e -> inputs.put(e.getKey(), e.getValue().asString()));
        List<String> unexpected = inputs.keySet().stream().filter(k -> !declared.containsKey(k)).toList();
        if (!unexpected.isEmpty()) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "Unexpected inputs provided: " + unexpected);

        Run run = new Run();
        run.id = ids.incrementAndGet();
        run.repo = repo;
        run.title = substitute(String.valueOf(workflow.get("run-name")), inputs);
        runs.put(run.id, run);
        Map<?, ?> job = map(map(workflow.get("jobs")).values().iterator().next());
        Thread.ofVirtual().start(() -> execute(run, commit, job, inputs));
        return Map.of("workflow_run_id", run.id, "run_url", server.webUrl() + "/api/repos/" + repo + "/actions/runs/" + run.id, "html_url", url(run));
    }

    @GetMapping("/api/repos/{owner}/{name}/actions/runs/{id}")
    public Map<String, Object> run(@PathVariable String owner, @PathVariable String name, @PathVariable long id,
                                   @RequestHeader(value = "Authorization", required = false) String auth) {
        Run run = find(repo(owner, name, auth), id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", run.id);
        out.put("status", run.conclusion == null ? "in_progress" : "completed");
        out.put("conclusion", run.conclusion);
        out.put("html_url", url(run));
        return out;
    }

    @GetMapping("/api/repos/{owner}/{name}/actions/runs/{id}/jobs")
    public Map<String, Object> jobs(@PathVariable String owner, @PathVariable String name, @PathVariable long id,
                                    @RequestHeader(value = "Authorization", required = false) String auth) {
        Run run = find(repo(owner, name, auth), id);
        List<Map<String, Object>> steps = new ArrayList<>();
        for (Step s : run.steps) {
            Map<String, Object> step = new LinkedHashMap<>();
            step.put("name", s.name);
            step.put("conclusion", s.conclusion);
            steps.add(step);
        }
        Map<String, Object> job = new LinkedHashMap<>();
        job.put("name", "integration");
        job.put("conclusion", run.conclusion);
        job.put("steps", steps);
        return Map.of("total_count", 1, "jobs", List.of(job));
    }

    @GetMapping("/api/repos/{owner}/{name}/actions/runs/{id}/artifacts")
    public Map<String, Object> artifacts(@PathVariable String owner, @PathVariable String name, @PathVariable long id,
                                         @RequestHeader(value = "Authorization", required = false) String auth) {
        Run run = find(repo(owner, name, auth), id);
        return Map.of("artifacts", run.artifacts.entrySet().stream()
                .map(e -> Map.of("id", run.id, "name", e.getKey(), "size_in_bytes", e.getValue().length, "expired", false)).toList());
    }

    /** Like GitHub, redirects to a storage address that takes no credentials. */
    @GetMapping("/api/repos/{owner}/{name}/actions/artifacts/{id}/zip")
    public ResponseEntity<Void> download(@PathVariable String owner, @PathVariable String name, @PathVariable long id,
                                         @RequestHeader(value = "Authorization", required = false) String auth) {
        find(repo(owner, name, auth), id);
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(server.webUrl() + "/storage/" + id)).build();
    }

    @GetMapping("/storage/{id}")
    public ResponseEntity<byte[]> storage(@PathVariable long id, @RequestHeader(value = "Authorization", required = false) String auth) {
        if (auth != null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Only one auth mechanism allowed");
        Run run = runs.get(id);
        if (run == null || run.artifacts.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM).body(run.artifacts.values().iterator().next());
    }

    @PostMapping("/api/repos/{owner}/{name}/actions/runs/{id}/cancel")
    public ResponseEntity<Void> cancel(@PathVariable String owner, @PathVariable String name, @PathVariable long id,
                                       @RequestHeader(value = "Authorization", required = false) String auth) {
        Run run = find(repo(owner, name, auth), id);
        if (run.conclusion != null) return ResponseEntity.status(HttpStatus.CONFLICT).build();
        run.cancelled = true;
        Process p = run.process;
        if (p != null) {
            p.descendants().forEach(ProcessHandle::destroy);
            p.destroy();
        }
        return ResponseEntity.accepted().build();
    }

    @GetMapping(value = "/{owner}/{name}/actions/runs/{id}", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> page(@PathVariable String owner, @PathVariable String name, @PathVariable long id) {
        Run run = find(server.validRepo(owner, name), id);
        StringBuilder h = new StringBuilder("<h1>" + MockGitHubServer.esc(run.title) + "</h1><p class=muted>Workflow run in "
                + MockGitHubServer.esc(run.repo) + "</p><p>Result: <b>" + (run.conclusion == null ? "in progress" : run.conclusion) + "</b></p><ul>");
        for (Step s : run.steps) {
            h.append("<li>").append(MockGitHubServer.esc(s.name)).append(": ").append(s.conclusion == null ? "running" : s.conclusion).append("</li>");
        }
        return MockGitHubServer.page(run.title, h.append("</ul><pre>").append(MockGitHubServer.esc(run.log.toString())).append("</pre>").toString());
    }

    // --- runner --------------------------------------------------------------------------------------------------

    private void execute(Run run, String commit, Map<?, ?> job, Map<String, String> inputs) {
        Path workspace = null;
        boolean failed = false;
        try {
            workspace = Files.createTempDirectory("patchproof-mock-runner-");
            for (Object item : (List<?>) job.get("steps")) {
                Map<?, ?> step = map(item);
                String uses = string(step.get("uses"));
                Step s = new Step(step.get("name") != null ? string(step.get("name")) : uses != null ? "Run " + uses : "Run");
                run.steps.add(s);
                boolean always = string(step.get("if")) != null && string(step.get("if")).contains("always()");
                if ((failed || run.cancelled) && !always) {
                    s.conclusion = "skipped";
                    continue;
                }
                run.log.append("\n##[group]").append(s.name).append('\n');
                boolean ok;
                if (uses != null && uses.startsWith("actions/checkout@")) {
                    ok = sh(run, workspace, Map.of("URL", server.gitRoot().resolve(run.repo + ".git").toString(), "COMMIT", commit),
                            "git init -q . && git fetch -q \"$URL\" \"$COMMIT\" && git checkout -q FETCH_HEAD");
                } else if (uses != null && uses.startsWith("actions/upload-artifact@")) {
                    Path file = workspace.resolve(string(map(step.get("with")).get("path"))).normalize();
                    ok = true;
                    if (file.startsWith(workspace) && Files.isRegularFile(file)) {
                        run.artifacts.put(string(map(step.get("with")).get("name")), zip(file));
                    } else run.log.append("No files were found.\n");
                } else if (uses != null) {
                    run.log.append("Skipped by the mock runner.\n");
                    ok = true;
                } else {
                    Map<String, String> env = new LinkedHashMap<>();
                    map(job.get("env")).forEach((k, v) -> env.put(string(k), substitute(string(v), inputs)));
                    map(step.get("env")).forEach((k, v) -> env.put(string(k), substitute(string(v), inputs)));
                    env.put("GITHUB_SERVER_URL", server.gitRoot().toUri().toString().replaceFirst("/$", ""));
                    ok = sh(run, workspace, env, substitute(string(step.get("run")), inputs));
                }
                s.conclusion = run.cancelled ? "cancelled" : ok ? "success" : "failure";
                failed |= !ok;
            }
        } catch (IOException | RuntimeException e) {
            run.log.append(e).append('\n');
            failed = true;
        } finally {
            if (workspace != null) delete(workspace);
            run.conclusion = run.cancelled ? "cancelled" : failed ? "failure" : "success";
        }
    }

    private static boolean sh(Run run, Path dir, Map<String, String> env, String script) throws IOException {
        ProcessBuilder pb = new ProcessBuilder("bash", "--noprofile", "--norc", "-eo", "pipefail", "-c", script).directory(dir.toFile())
                .redirectErrorStream(true);
        pb.environment().putAll(env);
        Process p = pb.start();
        run.process = p;
        p.getOutputStream().close();
        try (var in = p.inputReader(StandardCharsets.UTF_8)) {
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                if (run.log.length() < 400_000) run.log.append(line).append('\n');
            }
            return p.waitFor() == 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            run.process = null;
        }
    }

    private static byte[] zip(Path file) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry(file.getFileName().toString()));
            Files.copy(file, zip);
        }
        return out.toByteArray();
    }

    private static void delete(Path dir) {
        try (var walk = Files.walk(dir)) {
            for (Path f : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(f);
        } catch (IOException e) {
            // a temporary folder; the system clears it
        }
    }

    private static String substitute(String text, Map<String, String> inputs) {
        String out = INPUT.matcher(text).replaceAll(m -> Matcher.quoteReplacement(inputs.getOrDefault(m.group(1), "")));
        return INPUT.matcher(text).find() ? out : EXPRESSION.matcher(text).replaceAll("");
    }

    private String repo(String owner, String name, String auth) {
        String repo = server.validRepo(owner, name);
        server.checkAuth(auth, repo);
        return repo;
    }

    private Run find(String repo, long id) {
        Run run = runs.get(id);
        if (run == null || !run.repo.equals(repo)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Not Found");
        return run;
    }

    private String url(Run run) {
        return server.webUrl() + "/" + run.repo + "/actions/runs/" + run.id;
    }

    private static Map<?, ?> map(Object o) {
        return o instanceof Map<?, ?> m ? m : Map.of();
    }

    private static String string(Object o) {
        return o == null ? null : o.toString();
    }
}
