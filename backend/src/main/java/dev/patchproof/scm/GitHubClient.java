package dev.patchproof.scm;

import dev.patchproof.config.PatchProofProperties;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

/**
 * Minimal GitHub client for remediation PRs: REST for pull requests and commit statuses, GraphQL for draft state
 * (REST cannot change it). Works against api.github.com or the local mock used by the demo.
 */
@Component
public class GitHubClient {

    public record PullRequest(int number, String nodeId, String htmlUrl, String headRef, String headSha,
                              boolean draft, String state) {}

    public static final String STATUS_CONTEXT = "patchproof/verify";

    private final RestClient http;
    private final GitHubTokenProvider tokens;

    public GitHubClient(PatchProofProperties properties, GitHubTokenProvider tokens) {
        this.tokens = tokens;
        this.http = RestClient.builder().baseUrl(properties.github().apiUrl())
                .defaultHeader(HttpHeaders.ACCEPT, "application/vnd.github+json")
                .defaultHeader("X-GitHub-Api-Version", "2022-11-28")
                .build();
    }

    public Optional<PullRequest> findOpenByHead(String fullName, String branch) {
        JsonNode list = http.get().uri("/repos/{owner}/{name}/pulls?state=open&head={head}",
                        vars(fullName, "head", owner(fullName) + ":" + branch))
                .header(HttpHeaders.AUTHORIZATION, auth(fullName)).retrieve().body(JsonNode.class);
        if (list == null || list.isEmpty()) return Optional.empty();
        return Optional.of(map(list.get(0)));
    }

    public PullRequest create(String fullName, String title, String head, String base, String body, boolean draft) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("title", title);
        req.put("head", head);
        req.put("base", base);
        req.put("body", body);
        req.put("draft", draft);
        return map(http.post().uri("/repos/{owner}/{name}/pulls", vars(fullName))
                .header(HttpHeaders.AUTHORIZATION, auth(fullName)).contentType(MediaType.APPLICATION_JSON)
                .body(req).retrieve().body(JsonNode.class));
    }

    public PullRequest update(String fullName, int number, String title, String body) {
        return map(http.patch().uri("/repos/{owner}/{name}/pulls/{n}", vars(fullName, "n", number))
                .header(HttpHeaders.AUTHORIZATION, auth(fullName)).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("title", title, "body", body)).retrieve().body(JsonNode.class));
    }

    public void setDraft(String fullName, String nodeId, boolean draft) {
        String mutation = draft
                ? "mutation($id: ID!) { convertPullRequestToDraft(input: {pullRequestId: $id}) { pullRequest { isDraft } } }"
                : "mutation($id: ID!) { markPullRequestReadyForReview(input: {pullRequestId: $id}) { pullRequest { isDraft } } }";
        JsonNode res = http.post().uri("/graphql").header(HttpHeaders.AUTHORIZATION, auth(fullName))
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("query", mutation, "variables", Map.of("id", nodeId))).retrieve().body(JsonNode.class);
        if (res != null && res.hasNonNull("errors")) {
            throw new IllegalStateException("GitHub GraphQL error: " + res.get("errors"));
        }
    }

    /** Attaches the verification result to the exact candidate commit. */
    public void createStatus(String fullName, String sha, String state, String description, String targetUrl) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("state", state);
        req.put("context", STATUS_CONTEXT);
        req.put("description", description.length() > 140 ? description.substring(0, 137) + "..." : description);
        if (targetUrl != null) req.put("target_url", targetUrl);
        http.post().uri("/repos/{owner}/{name}/statuses/{sha}", vars(fullName, "sha", sha))
                .header(HttpHeaders.AUTHORIZATION, auth(fullName)).contentType(MediaType.APPLICATION_JSON)
                .body(req).retrieve().toBodilessEntity();
    }

    private static String owner(String fullName) {
        return fullName.substring(0, fullName.indexOf('/'));
    }

    /** URI variables for "owner/name", kept as two path segments so the slash is not encoded. */
    private static Map<String, Object> vars(String fullName, Object... extra) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("owner", owner(fullName));
        v.put("name", fullName.substring(fullName.indexOf('/') + 1));
        for (int i = 0; i + 1 < extra.length; i += 2) v.put((String) extra[i], extra[i + 1]);
        return v;
    }

    private String auth(String fullName) {
        return "Bearer " + tokens.tokenFor(fullName);
    }

    private static PullRequest map(JsonNode pr) {
        return new PullRequest(pr.get("number").asInt(), pr.path("node_id").asString(""),
                pr.path("html_url").asString(""), pr.path("head").path("ref").asString(""),
                pr.path("head").path("sha").asString(""), pr.path("draft").asBoolean(false),
                pr.path("state").asString("open"));
    }
}
