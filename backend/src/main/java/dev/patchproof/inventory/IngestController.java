package dev.patchproof.inventory;

import dev.patchproof.jobs.JobQueue;
import dev.patchproof.repository.RepositoryService;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

/**
 * Endpoint CI calls after resolving dependencies. Authenticated by the repository's ingest token, not by an
 * operator session. See demo/ci/upload-maven-tree.sh for the client side.
 */
@RestController
@RequestMapping("/api/ingest")
public class IngestController {

    /** projectDir: the Maven project's folder, only needed when the repository has several. */
    public record MavenTreeUpload(String repository, String commitSha, String ref, List<JsonNode> modules, String projectDir) {}

    private final RepositoryService repositories;
    private final SnapshotService snapshots;
    private final JobQueue jobs;
    private final JdbcClient jdbc;

    public IngestController(RepositoryService repositories, SnapshotService snapshots, JobQueue jobs, JdbcClient jdbc) {
        this.jobs = jobs;
        this.jdbc = jdbc;
        this.repositories = repositories;
        this.snapshots = snapshots;
    }

    public record CommitNotice(String repository, String commitSha) {}

    /** For CI of any ecosystem: tells PatchProof about a new default-branch commit, whose inventory it then takes. */
    @PostMapping("/commit")
    public ResponseEntity<java.util.Map<String, Object>> commit(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody CommitNotice notice) {
        var repo = authenticate(authorization, notice.repository());
        String sha = notice.commitSha() == null ? "" : notice.commitSha().toLowerCase(java.util.Locale.ROOT);
        if (!sha.matches("[0-9a-f]{40}|[0-9a-f]{64}")) throw new IllegalArgumentException("commitSha must be a full commit id");
        InventoryRefreshJobHandler.request(jobs, jdbc, repo.id(), sha);
        return ResponseEntity.accepted().body(java.util.Map.of("queued", true));
    }

    @PostMapping("/maven-tree")
    public ResponseEntity<SnapshotService.ImportResult> mavenTree(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody MavenTreeUpload upload) {
        var repo = authenticate(authorization, upload.repository());
        var result = snapshots.importMaven(repo, upload.commitSha(), upload.ref(), upload.modules(), upload.projectDir());
        // The upload covers one project; read the others at the same commit.
        if (result.otherProjects()) InventoryRefreshJobHandler.request(jobs, jdbc, repo.id(), upload.commitSha().trim().toLowerCase(java.util.Locale.ROOT));
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result);
    }

    private RepositoryService.Repo authenticate(String authorization, String repository) {
        String token = authorization != null && authorization.startsWith("Bearer ")
                ? authorization.substring("Bearer ".length()).trim() : null;
        var repo = repositories.authenticate(repository, token)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                        "unknown repository or invalid ingest token"));
        if (!repo.enabled()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "repository is disabled");
        }
        return repo;
    }
}
