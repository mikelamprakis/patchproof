package dev.patchproof.advisory;

import dev.patchproof.advisory.AdvisoryStore.StoredAdvisory;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Makes sure the advisories OSV listed are stored: fetches records that are new or whose `modified` moved on. */
@Component
public class AdvisorySync {

    private static final Logger log = LoggerFactory.getLogger(AdvisorySync.class);

    private final OsvClient osv;
    private final AdvisoryStore store;

    public AdvisorySync(OsvClient osv, AdvisoryStore store) {
        this.osv = osv;
        this.store = store;
    }

    /** Returns the stored advisories for every listed id that is (or could be made) available. */
    public Map<String, StoredAdvisory> sync(Map<PackageKey, List<OsvClient.VulnRef>> results) {
        Map<String, Instant> listed = new HashMap<>();
        results.values().forEach(refs -> refs.forEach(r -> listed.merge(r.id(),
                r.modified() == null ? Instant.EPOCH : r.modified(), (a, b) -> a.isAfter(b) ? a : b)));
        Map<String, Instant> stored = store.modifiedOf(listed.keySet());
        for (var e : listed.entrySet()) {
            Instant have = stored.get(e.getKey());
            if (have != null && !e.getValue().isAfter(have)) continue;
            try {
                store.upsert(osv.getVulnerability(e.getKey()));
            } catch (OsvUnavailableException ex) {
                log.warn("Could not fetch advisory {}: {}", e.getKey(), ex.getMessage());
            }
        }
        return store.getAll(listed.keySet());
    }
}
