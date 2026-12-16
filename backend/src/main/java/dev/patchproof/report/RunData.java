package dev.patchproof.report;

import dev.patchproof.integration.IntegrationModel;
import dev.patchproof.remediation.RemediationModel.Build;
import dev.patchproof.remediation.RemediationModel.Plan;
import dev.patchproof.remediation.RemediationModel.Repair;
import dev.patchproof.remediation.RemediationModel.Verification;
import dev.patchproof.scan.RunCoordinator;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** Everything a run's reports and email need, loaded in one place. */
@Component
public class RunData {

    public record FindingRow(String advisoryId, List<String> aliases, String severity, String packageName,
                             String version, String scopes, List<String> fixedVersions, String origin) {}

    public record RepoResult(long repoId, String repository, String commit, String scanStatus, String scanNote,
                             Long attemptId, String attemptStatus, String outcome, String error, Plan plan,
                             Verification verification, Build build, Repair repair,
                             List<IntegrationModel.Result> tests, Integer prNumber, String prUrl, Boolean prDraft,
                             List<FindingRow> findings, List<NewWork> newWork) {}

    /** What this run found that is new: OPENED, REOPENED (vulnerable again) or FIX_ANNOUNCED. */
    public record NewWork(String event, String advisoryId, String packageName, String version,
                          List<String> fixedVersions) {}

    /** recipients: this run's email recipients, or null for the configured operator recipients. */
    public record Run(long id, String trigger, String requestedBy, Instant requestedAt, Instant startedAt,
                      boolean remediate, List<RepoResult> repositories, List<String> recipients) {

        public int newWorkCount() {
            return repositories.stream().mapToInt(r -> r.newWork().size()).sum();
        }
    }

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public RunData(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public Run load(long runId) {
        var head = jdbc.sql("""
                        SELECT trigger, requested_by, requested_at, started_at, remediate, recipients::text
                        FROM scan_run WHERE id = :id""")
                .param("id", runId).query((rs, n) -> new Object[] {rs.getString(1), rs.getString(2),
                        rs.getTimestamp(3).toInstant(), rs.getTimestamp(4) == null ? null : rs.getTimestamp(4).toInstant(),
                        rs.getBoolean(5), rs.getString(6)}).single();
        List<RepoResult> repos = jdbc.sql("""
                        SELECT sr.repository_id, r.full_name, d.commit_sha, sr.status, sr.note,
                               a.id AS attempt_id, a.status AS attempt_status, a.outcome, a.error,
                               a.plan::text AS plan, a.verification::text AS verification, a.build::text AS build, a.repair::text AS repair,
                               (SELECT json_agg(i.result ORDER BY i.id) FROM integration_run i
                                WHERE i.attempt_id = a.id AND i.result IS NOT NULL)::text AS tests,
                               pr.number, pr.url, pr.draft
                        FROM scan_repo sr
                        JOIN repository r ON r.id = sr.repository_id
                        LEFT JOIN dependency_snapshot d ON d.id = sr.snapshot_id
                        LEFT JOIN remediation_attempt a ON a.scan_run_id = sr.scan_run_id AND a.repository_id = sr.repository_id
                        LEFT JOIN pull_request pr ON pr.id = a.pull_request_id
                        WHERE sr.scan_run_id = :run ORDER BY r.full_name""")
                .param("run", runId)
                .query((rs, n) -> new RepoResult(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), (Long) rs.getObject("attempt_id"), rs.getString("attempt_status"),
                        rs.getString("outcome"), rs.getString("error"),
                        parse(rs.getString("plan"), Plan.class), parse(rs.getString("verification"), Verification.class),
                        parse(rs.getString("build"), Build.class),
                        parse(rs.getString("repair"), Repair.class), tests(rs.getString("tests")), (Integer) rs.getObject("number"), rs.getString("url"),
                        (Boolean) rs.getObject("draft"), List.of(), List.of()))
                .list();
        List<RepoResult> withFindings = new ArrayList<>();
        for (RepoResult r : repos) {
            withFindings.add(new RepoResult(r.repoId(), r.repository(), r.commit(), r.scanStatus(), r.scanNote(),
                    r.attemptId(), r.attemptStatus(), r.outcome(), r.error(), r.plan(), r.verification(), r.build(), r.repair(), r.tests(),
                    r.prNumber(), r.prUrl(), r.prDraft(), findings(r.repoId()), newWork(runId, r.repoId())));
        }
        return new Run(runId, (String) head[0], (String) head[1], (Instant) head[2], (Instant) head[3],
                (Boolean) head[4], withFindings, head[5] == null ? null : strings((String) head[5]));
    }

    private List<NewWork> newWork(long runId, long repoId) {
        return jdbc.sql("""
                        SELECT DISTINCT ON (f.id) e.type, f.canonical_advisory_id, f.package_name, f.version,
                               f.fixed_versions::text AS fixes
                        FROM finding_event e JOIN finding f ON f.id = e.finding_id
                        WHERE e.scan_run_id = :run AND f.repository_id = :repo AND e.type IN (:types)
                          AND f.status = 'OPEN'
                        ORDER BY f.id, e.id""")
                .param("run", runId).param("repo", repoId).param("types", RunCoordinator.ACTIONABLE_EVENTS)
                .query((rs, n) -> new NewWork(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        strings(rs.getString("fixes"))))
                .list();
    }

    private List<FindingRow> findings(long repoId) {
        return jdbc.sql("""
                        SELECT f.canonical_advisory_id, a.raw -> 'database_specific' ->> 'severity' AS severity,
                               f.package_name, f.version, f.fixed_versions::text AS fixes, f.origin,
                               (SELECT COALESCE(json_agg(DISTINCT al.alias), '[]') FROM advisory g
                                JOIN advisory_alias al ON al.advisory_id = g.id
                                WHERE g.canonical_id = f.canonical_advisory_id)::text AS aliases,
                               (SELECT string_agg(DISTINCT o.scope, ', ') FROM finding_occurrence o
                                WHERE o.finding_id = f.id AND o.snapshot_id = f.last_seen_snapshot_id) AS scopes
                        FROM finding f LEFT JOIN advisory a ON a.id = f.canonical_advisory_id
                        WHERE f.repository_id = :repo AND f.status = 'OPEN'
                        ORDER BY f.package_name, f.canonical_advisory_id""")
                .param("repo", repoId)
                .query((rs, n) -> new FindingRow(rs.getString(1), strings(rs.getString("aliases")), rs.getString(2),
                        rs.getString(3), rs.getString(4), rs.getString("scopes"), strings(rs.getString("fixes")),
                        rs.getString("origin")))
                .list();
    }

    private List<String> strings(String jsonArray) {
        List<String> out = new ArrayList<>();
        if (jsonArray != null) json.readTree(jsonArray).forEach(x -> out.add(x.asString()));
        return out;
    }

    private List<IntegrationModel.Result> tests(String value) {
        return value == null ? List.of() : List.of(json.readValue(value, IntegrationModel.Result[].class));
    }

    private <T> T parse(String value, Class<T> type) {
        if (value == null || value.equals("{}")) return null;
        return json.readValue(value, type);
    }
}
