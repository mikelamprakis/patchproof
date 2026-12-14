package dev.patchproof;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.patchproof.demo.MockOsvServer;
import dev.patchproof.jobs.JobWorker;
import dev.patchproof.repository.RepositoryService;
import dev.patchproof.trigger.TriggerService;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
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
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Milestone 3 acceptance: scheduled and continuous triggers run the same workflow as a manual run. Shows
 * detection on an unchanged repository, deduplication across triggers, findings preserved through an advisory
 * API failure, quiet continuous checks, a new inventory bringing a continuous check forward, and catch-up after
 * downtime. Triggers are fired the way the scheduler does it (due next_run_at, then fireDue).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("demo")
@Testcontainers
class TriggerAcceptanceTest {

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
        registry.add("patchproof.triggers.enabled", () -> "false");   // the test fires triggers itself
        registry.add("patchproof.github.app.id", () -> "");
        registry.add("patchproof.data-dir", () -> System.getProperty("java.io.tmpdir") + "/patchproof-test-no-data");
    }

    private static final String COMMIT_A = "a".repeat(40);
    private static final String COMMIT_B = "b".repeat(40);
    private static final List<String> DEFAULT_RECIPIENTS = List.of("ops@patchproof.local", "security-lead@patchproof.local");

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired RepositoryService repositories;
    @Autowired TriggerService triggers;
    @Autowired JobWorker worker;
    @Autowired MockOsvServer mockOsv;
    @Autowired JdbcClient jdbc;
    @MockitoBean JavaMailSender mail;

    private long repoId;
    private String token;

    @BeforeEach
    void reset() throws Exception {
        jdbc.sql("""
                TRUNCATE run_trigger, email_outbox, run_report, pull_request, remediation_attempt,
                         finding_event, finding_occurrence, finding, scan_repo, scan_run, job, osv_lookup,
                         advisory_alias, advisory_affected, advisory, snapshot_package, snapshot_module,
                         dependency_snapshot, repository, github_installation RESTART IDENTITY CASCADE""").update();
        mockOsv.useScenario("day1");
        mockOsv.setOutage(false);
        when(mail.createMimeMessage()).thenAnswer(i -> new MimeMessage((Session) null));
        var registered = repositories.register("demo/orders-service", "main");
        repoId = registered.repository().id();
        token = registered.ingestToken();
    }

    @Test
    void continuousChecksDetectANewAdvisoryOnAnUnchangedCommitAndOtherwiseStayQuiet() throws Exception {
        upload(COMMIT_A);
        long trigger = createTrigger(Map.of("name", "Watch orders", "mode", "CONTINUOUS", "pollMinutes", 5,
                "repositoryIds", List.of(repoId), "remediate", false, "recipients", List.of("oncall@example.com")));
        JsonNode created = getTrigger(trigger);
        assertThat(Instant.parse(created.get("nextRunAt").asString()))
                .isBetween(Instant.now().plus(Duration.ofMinutes(4)), Instant.now().plus(Duration.ofMinutes(6)));

        // First check: everything is new (onboarding), so the trigger's own recipient is told.
        long run1 = fire(trigger);
        assertThat(run(run1)).containsEntry("trigger", "CONTINUOUS").containsEntry("status", "COMPLETED");
        assertThat(findings("OPEN")).hasSize(2);
        assertThat(emails(run1)).containsExactly("oncall@example.com");

        // Same commit, same advisories: a routine check stays quiet.
        long run2 = fire(trigger);
        assertThat(run(run2)).containsEntry("status", "COMPLETED")
                .containsEntry("notice", "No new actionable work: no email sent");
        assertThat(emails(run2)).isEmpty();
        assertThat(reports(run2)).isEmpty();

        // A new advisory is published for a version the unchanged commit already uses.
        mockOsv.useScenario("day2");
        long run3 = fire(trigger);
        List<JsonNode> fresh = findings("OPEN").stream().filter(f -> f.get("firstSeenScanId").asLong() == run3).toList();
        assertThat(fresh).singleElement().satisfies(f -> {
            assertThat(f.get("advisoryId").asString()).isEqualTo("GHSA-mjmj-j48q-9wg2");
            assertThat(f.get("origin").asString()).isEqualTo("NEW_ADVISORY");
            assertThat(f.get("firstSeenCommit").asString()).isEqualTo(COMMIT_A);
        });
        assertThat(emails(run3)).containsExactly("oncall@example.com");
        var email = jdbc.sql("SELECT subject, body_text FROM email_outbox WHERE scan_run_id = :r").param("r", run3)
                .query().singleRow();
        assertThat((String) email.get("subject")).isEqualTo("PatchProof run #" + run3 + ": 1 new finding");
        assertThat((String) email.get("body_text")).contains("New since the last check")
                .contains("org.yaml:snakeyaml 1.31, GHSA-mjmj-j48q-9wg2 (new, fixed in 2.0)");
        assertThat(reports(run3)).containsExactly("SUMMARY");
        assertThat(report(run3, "SUMMARY")).contains("## New since the last check").contains("GHSA-mjmj-j48q-9wg2");

        // The run list shows which trigger started each run.
        JsonNode runs = json.readTree(mvc.perform(get("/api/scans").param("triggerId", String.valueOf(trigger))
                .with(user("operator"))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(runs).hasSize(3);
        assertThat(runs.get(0).get("triggerName").asString()).isEqualTo("Watch orders");
    }

    @Test
    void manualScheduledAndContinuousRunsShareOneFindingPerAdvisory() throws Exception {
        mockOsv.useScenario("day2");
        upload(COMMIT_A);
        long scheduled = createTrigger(Map.of("name", "Nightly", "mode", "SCHEDULED", "cron", "0 0 6 * * *",
                "timezone", "Europe/Athens", "remediate", false));
        long continuous = createTrigger(Map.of("name", "Watch", "mode", "CONTINUOUS", "pollMinutes", 10,
                "remediate", false));

        // The schedule is computed in the trigger's timezone.
        Instant expected = CronExpression.parse("0 0 6 * * *").next(Instant.now().atZone(ZoneId.of("Europe/Athens")))
                .toInstant();
        assertThat(Instant.parse(getTrigger(scheduled).get("nextRunAt").asString())).isEqualTo(expected);

        long manual = manualScan();
        long nightly = fire(scheduled);
        long watch = fire(continuous);

        assertThat(findings("OPEN")).hasSize(3);
        assertThat(jdbc.sql("SELECT count(*) FROM finding").query(Integer.class).single()).isEqualTo(3);
        assertThat(jdbc.sql("SELECT DISTINCT scan_run_id FROM finding_event WHERE type = 'OPENED'")
                .query(Long.class).list()).as("only the first run opened findings").containsExactly(manual);
        assertThat(run(nightly)).containsEntry("trigger", "SCHEDULED").containsEntry("status", "COMPLETED");
        assertThat(emails(nightly)).as("a scheduled run is the recurring report").hasSameElementsAs(DEFAULT_RECIPIENTS);
        assertThat(emails(watch)).as("nothing new for the continuous check").isEmpty();

        // A trigger never overlaps itself: while its run is queued, the next firing is skipped.
        makeDue(scheduled);
        assertThat(triggers.fireDue()).isTrue();
        long queued = getTrigger(scheduled).get("lastRunId").asLong();
        makeDue(scheduled);
        assertThat(triggers.fireDue()).isTrue();
        JsonNode t = getTrigger(scheduled);
        assertThat(t.get("lastRunId").asLong()).isEqualTo(queued);
        assertThat(t.get("lastNote").asString()).isEqualTo("skipped: its previous run #" + queued + " is still in progress");
        worker.drain();
        assertThat(findings("OPEN")).hasSize(3);
    }

    @Test
    void advisoryApiFailurePreservesFindingsAcrossTriggers() throws Exception {
        upload(COMMIT_A);
        long continuous = createTrigger(Map.of("name", "Watch", "mode", "CONTINUOUS", "pollMinutes", 5,
                "remediate", false));
        long scheduled = createTrigger(Map.of("name", "Weekly", "mode", "SCHEDULED", "cron", "0 0 7 * * MON",
                "remediate", false));
        fire(continuous);
        assertThat(findings("OPEN")).hasSize(2);

        mockOsv.setOutage(true);
        long quiet = fire(continuous);
        assertThat(run(quiet)).containsEntry("status", "INCOMPLETE")
                .containsEntry("notice", "Detection incomplete (previous findings kept) and nothing new found: no email sent");
        assertThat(emails(quiet)).isEmpty();
        assertThat(findings("OPEN")).hasSize(2);

        long weekly = fire(scheduled);
        assertThat(run(weekly)).containsEntry("status", "INCOMPLETE");
        assertThat(findings("OPEN")).hasSize(2);
        assertThat(findings("RESOLVED")).isEmpty();
        assertThat(reports(weekly)).containsExactly("FAILURES", "SUMMARY");
        assertThat(report(weekly, "FAILURES")).contains("detection incomplete");
        assertThat(emails(weekly)).hasSameElementsAs(DEFAULT_RECIPIENTS);

        // OSV is back: nothing was lost, so nothing is new.
        mockOsv.setOutage(false);
        long recovered = fire(continuous);
        assertThat(run(recovered)).containsEntry("status", "COMPLETED");
        assertThat(emails(recovered)).isEmpty();
        assertThat(findings("OPEN")).hasSize(2);
    }

    @Test
    void aNewInventoryBringsContinuousChecksForward() throws Exception {
        upload(COMMIT_A);
        long continuous = createTrigger(Map.of("name", "Watch", "mode", "CONTINUOUS", "pollMinutes", 60,
                "remediate", false));
        long scheduled = createTrigger(Map.of("name", "Nightly", "mode", "SCHEDULED", "cron", "0 0 6 * * *",
                "remediate", false));
        Instant scheduledNext = Instant.parse(getTrigger(scheduled).get("nextRunAt").asString());

        assertThat(upload(COMMIT_A)).as("same tree again: unchanged").isEqualTo(200);
        assertThat(Instant.parse(getTrigger(continuous).get("nextRunAt").asString()))
                .isAfter(Instant.now().plus(Duration.ofMinutes(55)));

        assertThat(upload(COMMIT_B)).isEqualTo(201);
        assertThat(Instant.parse(getTrigger(continuous).get("nextRunAt").asString()))
                .isBefore(Instant.now().plus(Duration.ofSeconds(31)));
        assertThat(Instant.parse(getTrigger(scheduled).get("nextRunAt").asString())).isEqualTo(scheduledNext);
    }

    @Test
    void aTriggerMissedDuringDowntimeFiresOnce() throws Exception {
        upload(COMMIT_A);
        long trigger = createTrigger(Map.of("name", "Hourly", "mode", "SCHEDULED", "cron", "0 0 * * * *",
                "remediate", false));
        jdbc.sql("UPDATE run_trigger SET next_run_at = now() - interval '3 days' WHERE id = :id")
                .param("id", trigger).update();
        assertThat(triggers.fireDue()).isTrue();
        assertThat(triggers.fireDue()).as("72 missed slots, one run").isFalse();
        assertThat(jdbc.sql("SELECT count(*) FROM scan_run").query(Integer.class).single()).isEqualTo(1);
        assertThat(Instant.parse(getTrigger(trigger).get("nextRunAt").asString())).isAfter(Instant.now());
    }

    @Test
    void invalidSettingsAreRejected() throws Exception {
        for (var settings : List.<Map<String, Object>>of(
                Map.of("name", "x", "mode", "SCHEDULED", "cron", "every day"),
                Map.of("name", "x", "mode", "SCHEDULED", "cron", "0 0 6 * * *", "timezone", "Mars/Olympus"),
                Map.of("name", "x", "mode", "CONTINUOUS", "pollMinutes", 1),
                Map.of("name", "x", "mode", "CONTINUOUS", "pollMinutes", 5, "repositoryIds", List.of(999)),
                Map.of("name", "x", "mode", "CONTINUOUS", "pollMinutes", 5, "recipients", List.of("not-an-email")),
                Map.of("name", "", "mode", "CONTINUOUS", "pollMinutes", 5))) {
            mvc.perform(post("/api/triggers").with(user("operator")).with(csrf())
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(settings)))
                    .andExpect(status().isBadRequest());
        }
        long id = createTrigger(Map.of("name", "Watch", "mode", "CONTINUOUS", "pollMinutes", 5));
        mvc.perform(put("/api/triggers/" + id).with(user("operator")).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("name", "Watch", "mode", "CONTINUOUS",
                                "pollMinutes", 15, "enabled", false))))
                .andExpect(status().isOk());
        JsonNode updated = getTrigger(id);
        assertThat(updated.get("enabled").asBoolean()).isFalse();
        assertThat(updated.get("nextRunAt").isNull()).isTrue();
        assertThat(updated.get("remediate").asBoolean()).as("remediation is on unless switched off").isTrue();
    }

    // --- helpers -----------------------------------------------------------------------------------------------

    private long createTrigger(Map<String, Object> settings) throws Exception {
        String body = mvc.perform(post("/api/triggers").with(user("operator")).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(settings)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return json.readTree(body).get("id").asLong();
    }

    private JsonNode getTrigger(long id) throws Exception {
        return json.readTree(mvc.perform(get("/api/triggers/" + id).with(user("operator")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private void makeDue(long trigger) {
        jdbc.sql("UPDATE run_trigger SET next_run_at = now() - interval '1 second' WHERE id = :id")
                .param("id", trigger).update();
    }

    /** As the scheduler does it: the trigger becomes due, fires, and its run is processed. */
    private long fire(long trigger) {
        makeDue(trigger);
        assertThat(triggers.fireDue()).isTrue();
        worker.drain();
        return jdbc.sql("SELECT last_run_id FROM run_trigger WHERE id = :id").param("id", trigger)
                .query(Long.class).single();
    }

    private long manualScan() throws Exception {
        String response = mvc.perform(post("/api/scans").with(user("operator")).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"repositoryIds\":[" + repoId + "]}"))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        worker.drain();
        return json.readTree(response).get("id").asLong();
    }

    private int upload(String commit) throws Exception {
        List<JsonNode> modules = new ArrayList<>();
        for (String module : List.of("orders-core", "orders-api")) {
            try (var in = getClass().getResourceAsStream("/maven-tree/" + module + ".json")) {
                modules.add(json.readTree(in));
            }
        }
        String body = json.writeValueAsString(Map.of("repository", "demo/orders-service", "commitSha", commit,
                "ref", "refs/heads/main", "modules", modules));
        return mvc.perform(post("/api/ingest/maven-tree").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn().getResponse().getStatus();
    }

    private Map<String, Object> run(long id) {
        return jdbc.sql("""
                        SELECT trigger AS "trigger", status AS "status", COALESCE(notice, '') AS "notice"
                        FROM scan_run WHERE id = :id""").param("id", id).query().singleRow();
    }

    private List<String> emails(long runId) {
        return jdbc.sql("SELECT recipient FROM email_outbox WHERE scan_run_id = :r AND status = 'SENT' ORDER BY recipient")
                .param("r", runId).query(String.class).list();
    }

    private List<String> reports(long runId) {
        return jdbc.sql("SELECT kind FROM run_report WHERE scan_run_id = :r ORDER BY kind").param("r", runId)
                .query(String.class).list();
    }

    private String report(long runId, String kind) {
        return jdbc.sql("SELECT markdown FROM run_report WHERE scan_run_id = :r AND kind = :k")
                .param("r", runId).param("k", kind).query(String.class).single();
    }

    private List<JsonNode> findings(String status) throws Exception {
        String body = mvc.perform(get("/api/findings").param("repositoryId", String.valueOf(repoId))
                        .param("status", status).with(user("operator")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        List<JsonNode> out = new ArrayList<>();
        json.readTree(body).forEach(out::add);
        return out;
    }
}
