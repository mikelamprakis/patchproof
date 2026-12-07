package dev.patchproof.inventory;

import dev.patchproof.repository.RepositoryService;
import java.util.List;
import org.springframework.http.HttpHeaders;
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

    public record MavenTreeUpload(String repository, String commitSha, String ref, List<JsonNode> modules) {}

    private final RepositoryService repositories;
    private final SnapshotService snapshots;

    public IngestController(RepositoryService repositories, SnapshotService snapshots) {
        this.repositories = repositories;
        this.snapshots = snapshots;
    }

    @PostMapping("/maven-tree")
    public ResponseEntity<SnapshotService.ImportResult> mavenTree(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody MavenTreeUpload upload) {
        String token = authorization != null && authorization.startsWith("Bearer ")
                ? authorization.substring("Bearer ".length()).trim() : null;
        var repo = repositories.authenticate(upload.repository(), token)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                        "unknown repository or invalid ingest token"));
        if (!repo.enabled()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "repository is disabled");
        }
        var result = snapshots.importMaven(repo, upload.commitSha(), upload.ref(), upload.modules());
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result);
    }
}
