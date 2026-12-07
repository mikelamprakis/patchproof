package dev.patchproof.advisory;

import dev.patchproof.config.PatchProofProperties;
import java.net.http.HttpClient;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

/**
 * Client for the OSV API (https://google.github.io/osv.dev/api/). Uses /v1/querybatch for exact package
 * versions, follows per-query pagination, and fetches full records from /v1/vulns/{id}.
 */
@Component
public class OsvClient {

    private static final Logger log = LoggerFactory.getLogger(OsvClient.class);

    public record VulnRef(String id, Instant modified) {}

    /** Result of a lookup: vulnerabilities per package, plus the packages that could not be checked. */
    public record BatchOutcome(Map<PackageKey, List<VulnRef>> results, Set<PackageKey> failed) {}

    private final RestClient http;
    private final PatchProofProperties.Osv props;

    public OsvClient(PatchProofProperties properties) {
        this.props = properties.osv();
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(props.timeout()).followRedirects(HttpClient.Redirect.NORMAL).build());
        factory.setReadTimeout(props.timeout());
        this.http = RestClient.builder().baseUrl(props.baseUrl()).requestFactory(factory).build();
    }

    /** Looks up every package. A failing chunk marks only its packages as failed; the rest still complete. */
    public BatchOutcome queryAll(List<PackageKey> packages) {
        Map<PackageKey, List<VulnRef>> results = new HashMap<>();
        Set<PackageKey> failed = new HashSet<>();
        for (int from = 0; from < packages.size(); from += props.batchSize()) {
            List<PackageKey> chunk = packages.subList(from, Math.min(packages.size(), from + props.batchSize()));
            try {
                results.putAll(queryChunk(chunk));
            } catch (OsvUnavailableException e) {
                log.warn("OSV lookup failed for {} packages: {}", chunk.size(), e.getMessage());
                failed.addAll(chunk);
            }
        }
        return new BatchOutcome(results, failed);
    }

    /** One querybatch call per page round: queries with a next_page_token are re-sent until exhausted. */
    Map<PackageKey, List<VulnRef>> queryChunk(List<PackageKey> chunk) {
        Map<PackageKey, List<VulnRef>> out = new LinkedHashMap<>();
        chunk.forEach(k -> out.put(k, new ArrayList<>()));
        Map<PackageKey, String> pending = new LinkedHashMap<>();
        chunk.forEach(k -> pending.put(k, null));
        int round = 0;
        while (!pending.isEmpty()) {
            if (++round > props.maxPagesPerQuery()) {
                throw new OsvUnavailableException("OSV pagination did not finish after " + round + " pages");
            }
            List<PackageKey> keys = new ArrayList<>(pending.keySet());
            List<Map<String, Object>> queries = new ArrayList<>();
            for (PackageKey k : keys) {
                Map<String, Object> q = new LinkedHashMap<>();
                q.put("package", Map.of("name", k.name(), "ecosystem", k.ecosystem()));
                q.put("version", k.version());
                if (pending.get(k) != null) q.put("page_token", pending.get(k));
                queries.add(q);
            }
            JsonNode response = withRetry("querybatch", () -> http.post().uri("/v1/querybatch")
                    .contentType(MediaType.APPLICATION_JSON).body(Map.of("queries", queries))
                    .retrieve().body(JsonNode.class));
            JsonNode results = response == null ? null : response.get("results");
            if (results == null || !results.isArray() || results.size() != keys.size()) {
                throw new OsvUnavailableException("OSV querybatch returned " +
                        (results == null ? "no results" : results.size() + " results for " + keys.size() + " queries"));
            }
            pending.clear();
            for (int i = 0; i < keys.size(); i++) {
                JsonNode result = results.get(i);
                for (JsonNode v : result.path("vulns")) {
                    out.get(keys.get(i)).add(new VulnRef(v.get("id").asString(),
                            v.hasNonNull("modified") ? Instant.parse(v.get("modified").asString()) : null));
                }
                String next = result.path("next_page_token").asString("");
                if (!next.isEmpty()) pending.put(keys.get(i), next);
            }
        }
        return out;
    }

    public JsonNode getVulnerability(String id) {
        JsonNode body = withRetry("vulns/" + id, () -> http.get().uri("/v1/vulns/{id}", id)
                .retrieve().body(JsonNode.class));
        if (body == null || !body.hasNonNull("id")) {
            throw new OsvUnavailableException("OSV returned an empty record for " + id);
        }
        return body;
    }

    private <T> T withRetry(String what, Supplier<T> call) {
        RestClientException last = null;
        for (int attempt = 1; attempt <= props.maxAttempts(); attempt++) {
            try {
                return call.get();
            } catch (HttpClientErrorException e) {
                if (e.getStatusCode().value() != 429) {
                    throw new OsvUnavailableException("OSV " + what + " rejected: " + e.getStatusCode());
                }
                last = e;
            } catch (RestClientException e) {
                last = e;
            }
            sleep(props.retryBackoff().multipliedBy(attempt).toMillis());
        }
        throw new OsvUnavailableException("OSV " + what + " failed after " + props.maxAttempts()
                + " attempts: " + last.getMessage());
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OsvUnavailableException("interrupted");
        }
    }
}
