package dev.patchproof.scm;

import dev.patchproof.config.PatchProofProperties;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** The part of GitHub Actions integration tests need: start a workflow, follow that exact run, read its results. */
@Component
public class GitHubActions {

    public record Run(long id, String url) {}

    /** status: queued, in_progress, completed and others. conclusion: null until completed. */
    public record State(String status, String conclusion) {
        public boolean completed() {
            return "completed".equals(status);
        }
    }

    /** An answer other than success. The message is safe to show. */
    public static final class ActionsException extends RuntimeException {
        private final int status;

        ActionsException(int status, String message) {
            super(message);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    private static final int MAX_ARTIFACT = 20 * 1024 * 1024;
    private static final int MAX_FILE = 10 * 1024 * 1024;

    private final String apiUrl;
    private final GitHubTokenProvider tokens;
    private final ObjectMapper json;
    // Redirects are followed by hand: an artifact download redirects to a storage host that must not see the token.
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    public GitHubActions(PatchProofProperties props, GitHubTokenProvider tokens, ObjectMapper json) {
        this.apiUrl = props.github().apiUrl();
        this.tokens = tokens;
        this.json = json;
    }

    public Run dispatch(String repo, String workflow, String ref, Map<String, String> inputs) {
        var body = json.writeValueAsString(Map.of("ref", ref, "inputs", inputs));
        HttpResponse<byte[]> res = send(repo, "POST", "/actions/workflows/" + workflow + "/dispatches", body);
        if (res.statusCode() == 404) {
            throw new ActionsException(404, "GitHub found no workflow " + workflow + " in " + repo + ". It must be in .github/workflows on the "
                    + "default branch, and PatchProof needs access to the repository.");
        }
        check(res, "start the workflow " + workflow + " in " + repo);
        JsonNode run = res.body().length == 0 ? null : json.readTree(res.body());
        if (run == null || !run.hasNonNull("workflow_run_id")) {
            throw new ActionsException(res.statusCode(), "GitHub started the workflow but did not say which run it is, so its result cannot be followed.");
        }
        return new Run(run.get("workflow_run_id").asLong(), run.path("html_url").asString(null));
    }

    public State state(String repo, long runId) {
        JsonNode run = read(repo, "/actions/runs/" + runId, "read the workflow run");
        return new State(run.path("status").asString(""), run.path("conclusion").asString(null));
    }

    /** "job / step" for every step that did not succeed, or the job itself when no step says why. */
    public List<String> failedSteps(String repo, long runId) {
        List<String> out = new ArrayList<>();
        for (JsonNode job : read(repo, "/actions/runs/" + runId + "/jobs?per_page=100", "read the jobs of the workflow run").path("jobs")) {
            if (!bad(job)) continue;
            int before = out.size();
            for (JsonNode step : job.path("steps")) {
                if (bad(step)) out.add(job.path("name").asString("job") + " / " + step.path("name").asString("step"));
            }
            if (out.size() == before) out.add(job.path("name").asString("job"));
        }
        return out;
    }

    /** One file from an artifact of the run, or null when the run has no such artifact or file. */
    public byte[] artifactFile(String repo, long runId, String artifact, String file) {
        for (JsonNode a : read(repo, "/actions/runs/" + runId + "/artifacts?per_page=100", "list the artifacts of the workflow run").path("artifacts")) {
            if (!artifact.equals(a.path("name").asString("")) || a.path("expired").asBoolean(false)) continue;
            if (a.path("size_in_bytes").asLong(0) > MAX_ARTIFACT) throw new ActionsException(0, "The artifact " + artifact + " is too large.");
            HttpResponse<byte[]> res = send(repo, "GET", "/actions/artifacts/" + a.get("id").asLong() + "/zip", null);
            if (res.statusCode() / 100 == 3) {
                URI target = URI.create(apiUrl).resolve(res.headers().firstValue("location").orElseThrow());
                res = exchange(HttpRequest.newBuilder(target).timeout(Duration.ofMinutes(2)).GET().build());
            }
            check(res, "download the artifact " + artifact);
            try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(res.body()))) {
                for (ZipEntry e = zip.getNextEntry(); e != null; e = zip.getNextEntry()) {
                    if (!e.getName().equals(file)) continue;
                    byte[] content = zip.readNBytes(MAX_FILE + 1);
                    if (content.length > MAX_FILE) throw new ActionsException(0, file + " is too large.");
                    return content;
                }
            } catch (IOException e) {
                throw new ActionsException(0, "The artifact " + artifact + " is not a readable zip file.");
            }
        }
        return null;
    }

    public void cancel(String repo, long runId) {
        HttpResponse<byte[]> res = send(repo, "POST", "/actions/runs/" + runId + "/cancel", "{}");
        if (res.statusCode() != 409) check(res, "cancel the workflow run");   // 409: it has already finished
    }

    // --- http ----------------------------------------------------------------------------------------------------

    private static boolean bad(JsonNode n) {
        return switch (n.path("conclusion").asString("")) {
            case "", "success", "skipped", "neutral" -> false;
            default -> true;
        };
    }

    private JsonNode read(String repo, String path, String what) {
        HttpResponse<byte[]> res = send(repo, "GET", path, null);
        check(res, what);
        return json.readTree(res.body());
    }

    private HttpResponse<byte[]> send(String repo, String method, String path, String body) {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(apiUrl + "/repos/" + repo + path)).timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + tokens.actionsTokenFor(repo))
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2026-03-10");   // from this version on, starting a workflow returns its run
        if (body == null) req.method(method, HttpRequest.BodyPublishers.noBody());
        else req.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body));
        return exchange(req.build());
    }

    private HttpResponse<byte[]> exchange(HttpRequest req) {
        try {
            return http.send(req, info -> HttpResponse.BodySubscribers.mapping(HttpResponse.BodySubscribers.ofInputStream(), GitHubActions::limited));
        } catch (IOException e) {
            throw new ActionsException(0, "GitHub could not be reached (" + e.getClass().getSimpleName() + ").");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ActionsException(0, "Interrupted while talking to GitHub.");
        }
    }

    private static byte[] limited(InputStream in) {
        try (in) {
            return in.readNBytes(MAX_ARTIFACT);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private void check(HttpResponse<byte[]> res, String what) {
        int s = res.statusCode();
        if (s / 100 == 2) return;
        String message = "";
        try {
            message = json.readTree(res.body()).path("message").asString("");
        } catch (RuntimeException e) {
            // not JSON: the status has to do
        }
        if (s == 401 || s == 403) throw new ActionsException(s, GitHubTokenProvider.ACTIONS_PERMISSION);
        throw new ActionsException(s, "GitHub could not " + what + " (status " + s + (message.isEmpty() ? "" : ": " + message) + ").");
    }
}
