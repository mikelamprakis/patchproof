package dev.patchproof.advisory;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Persists OSV advisories with their aliases and affected ranges. Advisories that alias each other (for example
 * a GHSA record and a CVE record) share a canonical id, which findings are deduplicated by.
 */
@Component
public class AdvisoryStore {

    public record StoredAdvisory(String id, String canonicalId, String summary, Instant published,
                                 Instant modified, Instant withdrawn, List<String> aliases, JsonNode raw) {

        /** The {@code affected} entries for one package. */
        public List<JsonNode> affectedFor(String ecosystem, String packageName) {
            List<JsonNode> out = new ArrayList<>();
            for (JsonNode a : raw.path("affected")) {
                JsonNode pkg = a.path("package");
                if (pkg.path("ecosystem").asString("").equals(ecosystem)
                        && PackageKey.sameName(ecosystem, pkg.path("name").asString(""), packageName)) {
                    out.add(a);
                }
            }
            return out;
        }

        public List<String> applicableFixes(PackageKey key) {
            Set<String> fixes = new LinkedHashSet<>();
            for (JsonNode a : affectedFor(key.ecosystem(), key.name())) {
                fixes.addAll(OsvRangeEvaluator.applicableFixes(a, key.version()));
            }
            return List.copyOf(fixes);
        }
    }

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public AdvisoryStore(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public Map<String, Instant> modifiedOf(Collection<String> ids) {
        Map<String, Instant> out = new HashMap<>();
        if (ids.isEmpty()) return out;
        jdbc.sql("SELECT id, modified FROM advisory WHERE id IN (:ids)").param("ids", ids)
                .query((rs, n) -> out.put(rs.getString("id"), rs.getTimestamp("modified").toInstant())).list();
        return out;
    }

    @Transactional
    public StoredAdvisory upsert(JsonNode record) {
        String id = record.get("id").asString();
        List<String> aliases = new ArrayList<>();
        record.path("aliases").forEach(a -> aliases.add(a.asString()));
        String canonical = canonicalFor(id, aliases);

        jdbc.sql("""
                        INSERT INTO advisory (id, canonical_id, summary, details, published, modified, withdrawn,
                                              severity, refs, raw, fetched_at)
                        VALUES (:id, :canonical, :summary, :details, :published, :modified, :withdrawn,
                                :severity::jsonb, :refs::jsonb, :raw::jsonb, now())
                        ON CONFLICT (id) DO UPDATE SET
                            summary = EXCLUDED.summary, details = EXCLUDED.details,
                            published = EXCLUDED.published, modified = EXCLUDED.modified,
                            withdrawn = EXCLUDED.withdrawn, severity = EXCLUDED.severity,
                            refs = EXCLUDED.refs, raw = EXCLUDED.raw, fetched_at = now()""")
                .param("id", id).param("canonical", canonical)
                .param("summary", textOrNull(record, "summary"))
                .param("details", textOrNull(record, "details"))
                .param("published", timestamp(record, "published"))
                .param("modified", timestamp(record, "modified"))
                .param("withdrawn", timestamp(record, "withdrawn"))
                .param("severity", json.writeValueAsString(record.path("severity").isArray()
                        ? record.get("severity") : json.createArrayNode()))
                .param("refs", json.writeValueAsString(record.path("references").isArray()
                        ? record.get("references") : json.createArrayNode()))
                .param("raw", json.writeValueAsString(record))
                .update();

        jdbc.sql("DELETE FROM advisory_alias WHERE advisory_id = :id").param("id", id).update();
        for (String alias : new LinkedHashSet<>(aliases)) {
            jdbc.sql("INSERT INTO advisory_alias (advisory_id, alias) VALUES (:id, :alias)")
                    .param("id", id).param("alias", alias).update();
        }
        jdbc.sql("DELETE FROM advisory_affected WHERE advisory_id = :id").param("id", id).update();
        for (JsonNode a : record.path("affected")) {
            jdbc.sql("""
                            INSERT INTO advisory_affected (advisory_id, ecosystem, package_name, ranges, versions)
                            VALUES (:id, :eco, :name, :ranges::jsonb, :versions::jsonb)""")
                    .param("id", id)
                    .param("eco", a.path("package").path("ecosystem").asString(""))
                    .param("name", a.path("package").path("name").asString(""))
                    .param("ranges", json.writeValueAsString(a.path("ranges").isArray()
                            ? a.get("ranges") : json.createArrayNode()))
                    .param("versions", json.writeValueAsString(a.path("versions").isArray()
                            ? a.get("versions") : json.createArrayNode()))
                    .update();
        }
        return get(id).orElseThrow();
    }

    public Optional<StoredAdvisory> get(String id) {
        return getAll(List.of(id)).values().stream().findFirst();
    }

    public Map<String, StoredAdvisory> getAll(Collection<String> ids) {
        Map<String, StoredAdvisory> out = new HashMap<>();
        if (ids.isEmpty()) return out;
        jdbc.sql("""
                        SELECT a.id, a.canonical_id, a.summary, a.published, a.modified, a.withdrawn, a.raw::text AS raw,
                               COALESCE((SELECT json_agg(alias ORDER BY alias) FROM advisory_alias WHERE advisory_id = a.id),
                                        '[]')::text AS aliases
                        FROM advisory a WHERE a.id IN (:ids)""")
                .param("ids", ids)
                .query((rs, n) -> {
                    List<String> aliases = new ArrayList<>();
                    json.readTree(rs.getString("aliases")).forEach(x -> aliases.add(x.asString()));
                    var adv = new StoredAdvisory(rs.getString("id"), rs.getString("canonical_id"),
                            rs.getString("summary"), instant(rs.getTimestamp("published")),
                            instant(rs.getTimestamp("modified")), instant(rs.getTimestamp("withdrawn")),
                            aliases, json.readTree(rs.getString("raw")));
                    return out.put(adv.id(), adv);
                }).list();
        return out;
    }

    /** Joins an existing alias group if this record or any alias is already known; else starts a new group. */
    private String canonicalFor(String id, List<String> aliases) {
        var own = jdbc.sql("SELECT canonical_id FROM advisory WHERE id = :id").param("id", id)
                .query(String.class).optional();
        if (own.isPresent()) return own.get();
        List<String> ids = new ArrayList<>(aliases);
        ids.add(id);
        return jdbc.sql("""
                        SELECT canonical_id FROM advisory WHERE id IN (:ids)
                        UNION
                        SELECT a.canonical_id FROM advisory a JOIN advisory_alias al ON al.advisory_id = a.id
                        WHERE al.alias IN (:ids)
                        ORDER BY 1 LIMIT 1""")
                .param("ids", ids).query(String.class).optional().orElse(id);
    }

    private static String textOrNull(JsonNode n, String field) {
        return n.hasNonNull(field) ? n.get(field).asString() : null;
    }

    private static Timestamp timestamp(JsonNode n, String field) {
        return n.hasNonNull(field) ? Timestamp.from(Instant.parse(n.get(field).asString())) : null;
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
