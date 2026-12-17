package dev.patchproof.scan;

import dev.patchproof.advisory.AdvisoryStore.StoredAdvisory;
import dev.patchproof.advisory.OsvClient.VulnRef;
import dev.patchproof.advisory.PackageKey;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * Maps OSV results back onto one repository's snapshot and updates its findings in a single transaction.
 *
 * <ul>
 *   <li>A new finding is classified as ONBOARDING (first scan of the repository), NEW_ADVISORY (the package
 *       version was already present in the last scanned snapshot, so an advisory is new) or
 *       INTRODUCED_BY_CHANGE (the package version arrived with a dependency change).</li>
 *   <li>An existing finding whose advisory now lists a fix gets a FIX_ANNOUNCED event.</li>
 *   <li>Findings are resolved only when their package was actually checked. If OSV could not answer for a
 *       package, its previous findings are kept and the repository scan is marked INCOMPLETE.</li>
 * </ul>
 */
@Component
public class FindingReconciler {

    public record Result(String status, int open, int created, int resolved, String note) {}

    private record Occurrence(PackageKey key, String project, String module, String scope, boolean direct, String pathJson) {}

    private record ExistingFinding(long id, String status, String fixedVersionsJson) {}

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public FindingReconciler(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional
    public Result reconcile(long runId, long repoId, long snapshotId, Map<PackageKey, List<VulnRef>> lookups,
                            Set<PackageKey> failedLookups, Map<String, StoredAdvisory> advisories) {
        // Serialise finding updates per repository across concurrent runs.
        jdbc.sql("SELECT pg_advisory_xact_lock(:k)").param("k", 7_000_000_000L + repoId)
                .query((rs, n) -> 1).single();

        Optional<Long> baseline = jdbc.sql("""
                        SELECT snapshot_id FROM scan_repo
                        WHERE repository_id = :repo AND scan_run_id <> :run AND status IN ('COMPLETED', 'INCOMPLETE')
                        ORDER BY completed_at DESC LIMIT 1""")
                .param("repo", repoId).param("run", runId).query(Long.class).optional();
        Set<PackageKey> baselinePackages = new HashSet<>();
        baseline.ifPresent(b -> baselinePackages.addAll(jdbc.sql(
                        "SELECT DISTINCT ecosystem, name, version FROM snapshot_package WHERE snapshot_id = :s")
                .param("s", b)
                .query((rs, n) -> new PackageKey(rs.getString(1), rs.getString(2), rs.getString(3))).list()));

        Set<String> baselineProjects = new HashSet<>();
        baseline.ifPresent(b -> baselineProjects.addAll(jdbc.sql(
                        "SELECT DISTINCT ecosystem || ':' || project_dir FROM snapshot_module WHERE snapshot_id = :s")
                .param("s", b).query(String.class).list()));

        Map<PackageKey, List<Occurrence>> occurrences = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT p.ecosystem, p.name, p.version, p.scope, p.direct, p.path::text AS path, m.coordinates, m.project_dir
                        FROM snapshot_package p JOIN snapshot_module m ON m.id = p.module_id
                        WHERE p.snapshot_id = :s ORDER BY p.id""")
                .param("s", snapshotId)
                .query((rs, n) -> {
                    var key = new PackageKey(rs.getString("ecosystem"), rs.getString("name"), rs.getString("version"));
                    return occurrences.computeIfAbsent(key, k -> new ArrayList<>()).add(new Occurrence(key,
                            rs.getString("project_dir"), rs.getString("coordinates"), rs.getString("scope"), rs.getBoolean("direct"),
                            rs.getString("path")));
                }).list();

        Set<PackageKey> uncertain = new HashSet<>();
        Set<Long> matched = new HashSet<>();
        int created = 0;
        for (var entry : occurrences.entrySet()) {
            PackageKey key = entry.getKey();
            if (failedLookups.contains(key) || !lookups.containsKey(key)) {
                uncertain.add(key);
                continue;
            }
            Set<String> canonicalSeen = new HashSet<>();
            for (VulnRef ref : lookups.get(key)) {
                StoredAdvisory adv = advisories.get(ref.id());
                if (adv == null) {
                    uncertain.add(key);
                    continue;
                }
                if (adv.withdrawn() != null || !canonicalSeen.add(adv.canonicalId())) continue;
                String origin = baseline.isEmpty() ? "ONBOARDING"
                        : baselinePackages.contains(key) ? "NEW_ADVISORY"
                        // A project that was not covered before is being onboarded; nobody changed its dependencies.
                        : entry.getValue().stream().anyMatch(o -> baselineProjects.contains(key.ecosystem() + ":" + o.project()))
                        ? "INTRODUCED_BY_CHANGE" : "ONBOARDING";
                var upsert = upsertFinding(runId, repoId, snapshotId, key, adv, origin);
                matched.add(upsert.id());
                if (upsert.opened()) created++;
                for (Occurrence o : entry.getValue()) {
                    jdbc.sql("""
                                    INSERT INTO finding_occurrence (finding_id, snapshot_id, project_dir, module, scope, direct, path)
                                    VALUES (:f, :s, :dir, :m, :scope, :direct, :path::jsonb) ON CONFLICT DO NOTHING""")
                            .param("f", upsert.id()).param("s", snapshotId).param("m", o.module()).param("dir", o.project())
                            .param("scope", o.scope()).param("direct", o.direct()).param("path", o.pathJson())
                            .update();
                }
            }
        }

        int resolved = 0;
        var open = jdbc.sql("""
                        SELECT id, ecosystem, package_name, version FROM finding
                        WHERE repository_id = :repo AND status = 'OPEN'""")
                .param("repo", repoId)
                .query((rs, n) -> Map.entry(rs.getLong("id"), new PackageKey(rs.getString("ecosystem"),
                        rs.getString("package_name"), rs.getString("version")))).list();
        for (var f : open) {
            if (matched.contains(f.getKey()) || uncertain.contains(f.getValue())) continue;
            String reason = occurrences.containsKey(f.getValue())
                    ? "advisory no longer matches this version"
                    : switchedOff(f.getKey(), repoId) ? "its project is no longer covered"
                    : "package version no longer in the dependency tree";
            jdbc.sql("""
                            UPDATE finding SET status = 'RESOLVED', resolved_at = now(), last_seen_snapshot_id = :s
                            WHERE id = :id""")
                    .param("s", snapshotId).param("id", f.getKey()).update();
            event(f.getKey(), runId, "RESOLVED", Map.of("reason", reason, "snapshotId", snapshotId));
            resolved++;
        }

        int openCount = jdbc.sql("SELECT count(*) FROM finding WHERE repository_id = :repo AND status = 'OPEN'")
                .param("repo", repoId).query(Integer.class).single();
        String status = uncertain.isEmpty() ? "COMPLETED" : "INCOMPLETE";
        String note = uncertain.isEmpty() ? null : uncertain.size()
                + " package version(s) could not be checked against OSV; their previous findings were kept";
        jdbc.sql("""
                        UPDATE scan_repo SET status = :status, findings_open = :open, findings_new = :created,
                               findings_resolved = :resolved, note = :note, completed_at = now()
                        WHERE scan_run_id = :run AND repository_id = :repo""")
                .param("status", status).param("open", openCount).param("created", created)
                .param("resolved", resolved).param("note", note).param("run", runId).param("repo", repoId)
                .update();
        return new Result(status, openCount, created, resolved, note);
    }

    /** Whether the finding was only in projects that the operator has switched off since. */
    private boolean switchedOff(long findingId, long repoId) {
        return jdbc.sql("""
                        SELECT count(*) > 0 AND count(*) = count(*) FILTER (WHERE NOT p.enabled)
                        FROM finding f JOIN finding_occurrence o ON o.finding_id = f.id AND o.snapshot_id = f.last_seen_snapshot_id
                        LEFT JOIN repository_project p ON p.repository_id = :repo AND p.dir = o.project_dir AND p.ecosystem = f.ecosystem
                        WHERE f.id = :f""").param("repo", repoId).param("f", findingId).query(Boolean.class).single();
    }

    private record Upserted(long id, boolean opened) {}

    private Upserted upsertFinding(long runId, long repoId, long snapshotId, PackageKey key, StoredAdvisory adv,
                                   String origin) {
        String fixes = json.writeValueAsString(adv.applicableFixes(key));
        Optional<ExistingFinding> existing = jdbc.sql("""
                        SELECT id, status, fixed_versions::text AS fixed FROM finding
                        WHERE repository_id = :repo AND canonical_advisory_id = :adv
                          AND ecosystem = :eco AND package_name = :name AND version = :version""")
                .param("repo", repoId).param("adv", adv.canonicalId()).param("eco", key.ecosystem())
                .param("name", key.name()).param("version", key.version())
                .query((rs, n) -> new ExistingFinding(rs.getLong("id"), rs.getString("status"), rs.getString("fixed")))
                .optional();

        if (existing.isEmpty()) {
            long id = jdbc.sql("""
                            INSERT INTO finding (repository_id, canonical_advisory_id, ecosystem, package_name, version,
                                                 status, origin, fixed_versions, first_seen_at, first_seen_scan_id,
                                                 first_seen_snapshot_id, last_seen_at, last_seen_snapshot_id)
                            VALUES (:repo, :adv, :eco, :name, :version, 'OPEN', :origin, :fixes::jsonb, now(), :run,
                                    :s, now(), :s)
                            RETURNING id""")
                    .param("repo", repoId).param("adv", adv.canonicalId()).param("eco", key.ecosystem())
                    .param("name", key.name()).param("version", key.version()).param("origin", origin)
                    .param("fixes", fixes).param("run", runId).param("s", snapshotId)
                    .query(Long.class).single();
            event(id, runId, "OPENED", Map.of("advisoryId", adv.id(), "origin", origin));
            return new Upserted(id, true);
        }

        ExistingFinding f = existing.get();
        boolean reopened = f.status().equals("RESOLVED");
        jdbc.sql("""
                        UPDATE finding SET status = 'OPEN', resolved_at = NULL, fixed_versions = :fixes::jsonb,
                               last_seen_at = now(), last_seen_snapshot_id = :s
                        WHERE id = :id""")
                .param("fixes", fixes).param("s", snapshotId).param("id", f.id()).update();
        if (reopened) {
            event(f.id(), runId, "REOPENED", Map.of("advisoryId", adv.id(), "snapshotId", snapshotId));
        }
        var before = json.readValue(f.fixedVersionsJson(), List.class);
        var after = json.readValue(fixes, List.class);
        if (!Objects.equals(before, after)) {
            event(f.id(), runId, before.isEmpty() ? "FIX_ANNOUNCED" : "ADVISORY_UPDATED",
                    Map.of("advisoryId", adv.id(), "fixedVersionsBefore", before, "fixedVersionsAfter", after));
        }
        return new Upserted(f.id(), reopened);
    }

    private void event(long findingId, long runId, String type, Map<String, Object> detail) {
        jdbc.sql("""
                        INSERT INTO finding_event (finding_id, scan_run_id, type, detail)
                        VALUES (:f, :run, :type, :detail::jsonb)""")
                .param("f", findingId).param("run", runId).param("type", type)
                .param("detail", json.writeValueAsString(detail)).update();
    }
}
