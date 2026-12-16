package dev.patchproof.demo;

import dev.patchproof.advisory.OsvRangeEvaluator;
import dev.patchproof.config.PatchProofProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Local stand-in for api.osv.dev that serves recorded OSV records from demo/osv-fixtures/&lt;scenario&gt;/.
 * It speaks the real wire format (querybatch with pagination, vulns/{id}), so the production client is the code
 * under test. Only active when patchproof.demo.mock-osv.enabled=true.
 */
@RestController
@RequestMapping("/mock-osv/v1")
@ConditionalOnProperty(name = "patchproof.demo.mock-osv.enabled", havingValue = "true")
public class MockOsvServer {

    private final Path fixturesDir;
    private final int pageSize;
    private final ObjectMapper json;
    private final AtomicReference<String> scenario;
    private final AtomicBoolean outage = new AtomicBoolean(false);

    public MockOsvServer(PatchProofProperties properties, ObjectMapper json) {
        var mock = properties.demo().mockOsv();
        this.fixturesDir = Path.of(mock.fixturesDir()).toAbsolutePath().normalize();
        this.pageSize = Math.max(1, mock.pageSize());
        this.scenario = new AtomicReference<>(mock.scenario());
        this.json = json;
    }

    public String scenario() {
        return scenario.get();
    }

    public List<String> scenarios() throws IOException {
        try (Stream<Path> dirs = Files.list(fixturesDir)) {
            return dirs.filter(Files::isDirectory).map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    public void useScenario(String name) throws IOException {
        if (!scenarios().contains(name)) throw new IllegalArgumentException("unknown fixture scenario " + name);
        scenario.set(name);
    }

    public boolean outage() {
        return outage.get();
    }

    public void setOutage(boolean down) {
        outage.set(down);
    }

    @PostMapping("/querybatch")
    public ResponseEntity<Object> queryBatch(@RequestBody JsonNode body) throws IOException {
        if (outage.get()) return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        List<JsonNode> records = records();
        List<Object> results = new ArrayList<>();
        for (JsonNode q : body.path("queries")) {
            String eco = q.path("package").path("ecosystem").asString("");
            String name = q.path("package").path("name").asString("");
            String version = q.path("version").asString("");
            List<JsonNode> matches = records.stream().filter(r -> matches(r, eco, name, version)).toList();
            int offset = q.hasNonNull("page_token") ? Integer.parseInt(q.get("page_token").asString()) : 0;
            List<Map<String, String>> page = matches.stream().skip(offset).limit(pageSize)
                    .map(r -> Map.of("id", r.get("id").asString(), "modified", r.get("modified").asString()))
                    .toList();
            Map<String, Object> result = new LinkedHashMap<>();
            if (!page.isEmpty()) result.put("vulns", page);
            if (offset + pageSize < matches.size()) result.put("next_page_token", String.valueOf(offset + pageSize));
            results.add(result);
        }
        return ResponseEntity.ok(Map.of("results", results));
    }

    @GetMapping("/vulns/{id}")
    public ResponseEntity<JsonNode> vuln(@PathVariable String id) throws IOException {
        if (outage.get()) return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        return records().stream().filter(r -> r.get("id").asString().equals(id)).findFirst()
                .map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.notFound().build());
    }

    private static boolean matches(JsonNode record, String eco, String name, String version) {
        for (JsonNode a : record.path("affected")) {
            if (a.path("package").path("ecosystem").asString("").equals(eco)
                    && dev.patchproof.advisory.PackageKey.sameName(eco, a.path("package").path("name").asString(""), name)
                    && OsvRangeEvaluator.affects(a, version)) {
                return true;
            }
        }
        return false;
    }

    private List<JsonNode> records() throws IOException {
        Path dir = fixturesDir.resolve(scenario.get());
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.toString().endsWith(".json")).sorted(Comparator.naturalOrder())
                    .map(p -> json.readTree(p.toFile())).toList();
        }
    }
}
