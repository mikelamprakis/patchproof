package dev.patchproof.github;

import dev.patchproof.config.PatchProofProperties;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

/** Read-only GitHub calls for the app: installations, their repositories, and branch heads. */
@Component
public class GitHubAppApi {

    public record Installation(long id, String accountLogin, long accountId, String accountType,
                               String repositorySelection, boolean suspended) {}

    public record Repo(long id, String fullName, String defaultBranch, String cloneUrl, boolean isPrivate,
                       boolean archived) {}

    private static final int PAGE = 100;
    private static final int MAX_PAGES = 50;

    private final RestClient http;
    private final GitHubAppAuth auth;

    public GitHubAppApi(PatchProofProperties props, GitHubAppAuth auth) {
        this.auth = auth;
        this.http = RestClient.builder().baseUrl(props.github().apiUrl())
                .defaultHeader(HttpHeaders.ACCEPT, "application/vnd.github+json")
                .defaultHeader("X-GitHub-Api-Version", "2022-11-28")
                .build();
    }

    public List<Installation> installations() {
        List<Installation> out = new ArrayList<>();
        for (int page = 1; page <= MAX_PAGES; page++) {
            JsonNode list = http.get().uri("/app/installations?per_page={n}&page={p}", PAGE, page)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + auth.appJwt()).retrieve().body(JsonNode.class);
            if (list == null) break;
            list.forEach(i -> out.add(installation(i)));
            if (list.size() < PAGE) break;
        }
        return out;
    }

    /** Empty when the installation no longer exists. */
    public Optional<Installation> installation(long id) {
        try {
            return Optional.ofNullable(http.get().uri("/app/installations/{id}", id)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + auth.appJwt()).retrieve().body(JsonNode.class))
                    .map(GitHubAppApi::installation);
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode() == HttpStatus.NOT_FOUND) return Optional.empty();
            throw e;
        }
    }

    /** The repositories the installation can access: exactly what the owner selected on GitHub. */
    public List<Repo> repositories(long installationId) {
        String token = auth.installationToken(installationId);
        List<Repo> out = new ArrayList<>();
        for (int page = 1; page <= MAX_PAGES; page++) {
            JsonNode res = http.get().uri("/installation/repositories?per_page={n}&page={p}", PAGE, page)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token).retrieve().body(JsonNode.class);
            if (res == null) break;
            JsonNode repos = res.path("repositories");
            repos.forEach(r -> out.add(new Repo(r.get("id").asLong(), r.get("full_name").asString(),
                    r.path("default_branch").asString("main"), r.path("clone_url").asString(null),
                    r.path("private").asBoolean(false), r.path("archived").asBoolean(false))));
            if (repos.size() < PAGE) break;
        }
        return out;
    }

    /** The commit at the tip of a branch, or empty when the branch does not exist. */
    public Optional<String> branchHead(long installationId, String fullName, String branch) {
        int slash = fullName.indexOf('/');
        try {
            JsonNode res = http.get().uri("/repos/{owner}/{name}/branches/{branch}", fullName.substring(0, slash),
                            fullName.substring(slash + 1), branch)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + auth.installationToken(installationId))
                    .retrieve().body(JsonNode.class);
            return Optional.ofNullable(res).map(r -> r.path("commit").path("sha").asString(null));
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode() == HttpStatus.NOT_FOUND) return Optional.empty();
            throw e;
        }
    }

    private static Installation installation(JsonNode i) {
        JsonNode account = i.path("account");
        return new Installation(i.get("id").asLong(), account.path("login").asString(""), account.path("id").asLong(0),
                account.path("type").asString("User"), i.path("repository_selection").asString("selected"),
                i.hasNonNull("suspended_at"));
    }
}
