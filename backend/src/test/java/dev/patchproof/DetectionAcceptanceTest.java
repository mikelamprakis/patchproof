package dev.patchproof;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.patchproof.mock.MockOsvServer;
import dev.patchproof.jobs.JobWorker;
import dev.patchproof.repository.RepositoryService;
import dev.patchproof.scan.ScanService;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Milestone 1 acceptance: import one Maven tree and baseline it, then simulate a new OSV match against the same
 * commit. The two scans produce exactly one new finding with a dependency path and an advisory link. Also covers
 * an OSV outage (findings kept, scan INCOMPLETE) and a dependency change (resolved + introduced findings).
 *
 * <p>Runs on real PostgreSQL and talks to the mock OSV server over real HTTP, so the production OSV client
 * (batching, pagination with page size 1, record fetches) is exercised.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("mock")
@Testcontainers
class DetectionAcceptanceTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        int port;
        try (var socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        registry.add("server.port", () -> port);
        registry.add("patchproof.osv.base-url", () -> "http://localhost:" + port + "/mock-osv");
        registry.add("patchproof.osv.retry-backoff", () -> "10ms");
        registry.add("patchproof.jobs.worker-enabled", () -> "false");
        registry.add("patchproof.github.app.id", () -> "");   // no GitHub App sync in this test
        registry.add("patchproof.data-dir", () -> System.getProperty("java.io.tmpdir") + "/patchproof-test-no-data");
    }

    private static final String COMMIT_A = "a".repeat(40);
    private static final String COMMIT_B = "b".repeat(40);

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired RepositoryService repositories;
    @Autowired ScanService scans;
    @Autowired JobWorker worker;
    @Autowired MockOsvServer mockOsv;
    @Autowired JdbcClient jdbc;

    private long repoId;
    private String token;

    @BeforeEach
    void reset() throws Exception {
        jdbc.sql("""
                TRUNCATE email_outbox, run_report, pull_request, remediation_attempt,
                         finding_event, finding_occurrence, finding, scan_repo, scan_run, job, osv_lookup,
                         advisory_alias, advisory_affected, advisory, snapshot_package, snapshot_module,
                         dependency_snapshot, repository, github_installation RESTART IDENTITY CASCADE""").update();
        mockOsv.useScenario("day1");
        mockOsv.setOutage(false);
        var registered = repositories.register("demo/orders-service", "main");
        repoId = registered.repository().id();
        token = registered.ingestToken();
    }

    @Test
    void secondScanOfUnchangedCommitFindsExactlyOneNewAdvisoryMatch() throws Exception {
        assertThat(upload(COMMIT_A, List.of(tree("orders-core"), tree("orders-api")))).isEqualTo(201);
        assertThat(upload(COMMIT_A, List.of(tree("orders-core"), tree("orders-api"))))
                .as("re-uploading the same tree for the same commit is idempotent").isEqualTo(200);

        // Scan 1 (baseline) with day-1 advisories.
        long scan1 = scanNow();
        assertThat(runStatus(scan1)).isEqualTo("COMPLETED");
        List<JsonNode> baseline = findings("OPEN");
        assertThat(baseline).hasSize(2);
        assertThat(baseline).allSatisfy(f -> assertThat(f.get("origin").asString()).isEqualTo("ONBOARDING"));

        // A new advisory is published for a package version the unchanged commit already uses.
        mockOsv.useScenario("day2");
        long scan2 = scanNow();
        assertThat(runStatus(scan2)).isEqualTo("COMPLETED");

        List<JsonNode> created = findings("OPEN").stream()
                .filter(f -> f.get("firstSeenScanId").asLong() == scan2).toList();
        assertThat(created).hasSize(1);
        JsonNode finding = created.getFirst();
        assertThat(finding.get("advisoryId").asString()).isEqualTo("GHSA-mjmj-j48q-9wg2");
        assertThat(finding.get("origin").asString()).isEqualTo("NEW_ADVISORY");
        assertThat(finding.get("packageName").asString()).isEqualTo("org.yaml:snakeyaml");
        assertThat(finding.get("version").asString()).isEqualTo("1.31");
        assertThat(finding.get("firstSeenCommit").asString()).isEqualTo(COMMIT_A);
        assertThat(finding.get("advisoryUrl").asString())
                .isEqualTo("https://osv.dev/vulnerability/GHSA-mjmj-j48q-9wg2");
        assertThat(texts(finding.get("aliases"))).contains("CVE-2022-1471");
        assertThat(texts(finding.get("fixedVersions"))).containsExactly("2.0");
        assertThat(finding.get("paths")).hasSize(1);
        assertThat(texts(finding.get("paths").get(0).get("path"))).containsExactly(
                "demo.orders:orders-api:1.0.0-SNAPSHOT",
                "com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:2.13.4",
                "org.yaml:snakeyaml:1.31");

        assertThat(scanRepo(scan2).get("findingsNew")).isEqualTo(1);
        assertThat(findings("OPEN")).hasSize(3);
        // snakeyaml 1.31 matches two advisories; with page size 1 the client had to follow next_page_token.
        assertThat(jdbc.sql("""
                        SELECT jsonb_array_length(vulns) FROM osv_lookup WHERE name = 'org.yaml:snakeyaml'""")
                .query(Integer.class).single()).isEqualTo(2);

        // Finding detail carries the advisory record and the event history.
        JsonNode detail = json.readTree(mvc.perform(get("/api/findings/" + finding.get("id").asLong())
                        .with(user("operator"))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertThat(detail.get("events").get(0).get("type").asString()).isEqualTo("OPENED");
        assertThat(detail.get("advisories").get(0).get("summary").asString()).contains("SnakeYaml");
    }

    @Test
    void osvOutageKeepsPreviousFindingsAndMarksScanIncomplete() throws Exception {
        upload(COMMIT_A, List.of(tree("orders-core"), tree("orders-api")));
        scanNow();
        assertThat(findings("OPEN")).hasSize(2);

        mockOsv.setOutage(true);
        long scan = scanNow();
        assertThat(runStatus(scan)).isEqualTo("INCOMPLETE");
        assertThat(scanRepo(scan).get("status")).isEqualTo("INCOMPLETE");
        assertThat(findings("OPEN")).hasSize(2);
        assertThat(findings("RESOLVED")).isEmpty();
    }

    @Test
    void dependencyChangeResolvesAndIntroducesFindings() throws Exception {
        mockOsv.useScenario("day2");
        upload(COMMIT_A, List.of(tree("orders-core"), tree("orders-api")));
        scanNow();
        assertThat(findings("OPEN")).hasSize(3);

        // Commit B: commons-text upgraded to the fixed 1.10.0, snakeyaml 1.30 added directly to orders-core.
        // As in a real build, orders-api resolves the upgraded version through orders-core too.
        ObjectNode core = (ObjectNode) tree("orders-core");
        ObjectNode api = (ObjectNode) tree("orders-api");
        setVersion(core, "commons-text", "1.10.0");
        setVersion(api, "commons-text", "1.10.0");
        ObjectNode yaml = core.withArray("children").addObject();
        yaml.put("groupId", "org.yaml").put("artifactId", "snakeyaml").put("version", "1.30")
                .put("type", "jar").put("scope", "compile").put("classifier", "").put("optional", "false");
        assertThat(upload(COMMIT_B, List.of(core, api))).isEqualTo(201);

        long scan = scanNow();
        assertThat(runStatus(scan)).isEqualTo("COMPLETED");
        assertThat(findings("RESOLVED")).singleElement()
                .satisfies(f -> assertThat(f.get("packageName").asString()).isEqualTo("org.apache.commons:commons-text"));
        List<JsonNode> introduced = findings("OPEN").stream()
                .filter(f -> f.get("origin").asString().equals("INTRODUCED_BY_CHANGE")).toList();
        assertThat(introduced).hasSize(2).allSatisfy(f -> {
            assertThat(f.get("version").asString()).isEqualTo("1.30");
            assertThat(f.get("firstSeenCommit").asString()).isEqualTo(COMMIT_B);
            assertThat(f.get("paths").get(0).get("direct").asBoolean()).isTrue();
        });
    }

    // --- helpers -----------------------------------------------------------------------------------------------

    private JsonNode tree(String module) throws Exception {
        try (var in = getClass().getResourceAsStream("/maven-tree/" + module + ".json")) {
            return json.readTree(in);
        }
    }

    private int upload(String commit, List<JsonNode> modules) throws Exception {
        String body = json.writeValueAsString(Map.of("repository", "demo/orders-service", "commitSha", commit,
                "ref", "refs/heads/main", "modules", modules));
        return mvc.perform(post("/api/ingest/maven-tree").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn().getResponse().getStatus();
    }

    private long scanNow() throws Exception {
        String response = mvc.perform(post("/api/scans").with(user("operator")).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"repositoryIds\":[" + repoId + "]}"))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        worker.drain();
        return json.readTree(response).get("id").asLong();
    }

    private String runStatus(long scanId) {
        return jdbc.sql("SELECT status FROM scan_run WHERE id = :id").param("id", scanId).query(String.class).single();
    }

    private Map<String, Object> scanRepo(long scanId) {
        return jdbc.sql("""
                        SELECT status AS "status", findings_new AS "findingsNew" FROM scan_repo
                        WHERE scan_run_id = :id""").param("id", scanId).query().singleRow();
    }

    private List<JsonNode> findings(String status) throws Exception {
        String body = mvc.perform(get("/api/findings").param("repositoryId", String.valueOf(repoId))
                        .param("status", status).with(user("operator")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        List<JsonNode> out = new ArrayList<>();
        json.readTree(body).forEach(out::add);
        return out;
    }

    private static void setVersion(JsonNode node, String artifactId, String version) {
        for (JsonNode child : node.path("children")) {
            if (child.get("artifactId").asString().equals(artifactId)) ((ObjectNode) child).put("version", version);
            setVersion(child, artifactId, version);
        }
    }

    private static List<String> texts(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asString()));
        return out;
    }
}
