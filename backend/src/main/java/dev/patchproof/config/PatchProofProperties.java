package dev.patchproof.config;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("patchproof")
public record PatchProofProperties(
        @DefaultValue Osv osv,
        @DefaultValue Jobs jobs,
        @DefaultValue Security security,
        @DefaultValue Demo demo) {

    /** OSV API client. Point base-url at the demo mock to replay recorded fixtures. */
    public record Osv(
            @DefaultValue("https://api.osv.dev") String baseUrl,
            @DefaultValue("1000") int batchSize,
            @DefaultValue("3") int maxAttempts,
            @DefaultValue("500ms") Duration retryBackoff,
            @DefaultValue("20s") Duration timeout,
            @DefaultValue("50") int maxPagesPerQuery) {}

    public record Jobs(
            @DefaultValue("true") boolean workerEnabled,
            @DefaultValue("10m") Duration lease,
            @DefaultValue("5s") Duration retryBaseDelay) {}

    public record Security(@DefaultValue List<Operator> operators) {}

    /** Password must be a Spring encoded value such as {bcrypt}$2y$10$... */
    public record Operator(String username, String password) {}

    public record Demo(@DefaultValue MockOsv mockOsv) {}

    public record MockOsv(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("../demo/osv-fixtures") String fixturesDir,
            @DefaultValue("day1") String scenario,
            @DefaultValue("1") int pageSize) {}
}
