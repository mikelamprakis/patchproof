package dev.patchproof.remediation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.patchproof.advisory.OsvClient;
import dev.patchproof.advisory.PackageKey;
import dev.patchproof.ecosystem.Ecosystems;
import dev.patchproof.ecosystem.MavenAdapter;
import dev.patchproof.remediation.RemediationModel.Evidence;
import dev.patchproof.remediation.RemediationModel.FindingInfo;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class RemediationPlannerTest {

    static final String PG = "org.postgresql:postgresql";

    final MavenRegistry registry = mock(MavenRegistry.class);
    final OsvClient osv = mock(OsvClient.class);
    final RemediationPlanner planner = new RemediationPlanner(new Ecosystems(List.of(new MavenAdapter(null, null, registry, null))), osv);

    static FindingInfo finding(String advisory, String version, String fixed) {
        return new FindingInfo(1, advisory, List.of(), "HIGH", "x", "Maven", PG, version, List.of(fixed),
                List.of(List.of("app", PG + ":" + version)), List.of("runtime"), List.of());
    }

    @Test
    void skipsAFixedVersionThatHasANewerAdvisoryOfItsOwn() {
        // 42.7.3 is fixed in 42.7.11, but 42.7.4–42.7.11 carry GHSA-j92g (fixed in 42.7.12): moving to 42.7.11
        // would introduce it. The planner must go one step further.
        when(registry.versions("org.postgresql", "postgresql"))
                .thenReturn(List.of("42.7.3", "42.7.10", "42.7.11", "42.7.12", "43.0.0-rc1"));
        when(osv.queryAll(anyList())).thenReturn(new OsvClient.BatchOutcome(Map.of(
                new PackageKey("Maven", PG, "42.7.11"), List.of(new OsvClient.VulnRef("GHSA-j92g-9f8w-j867", Instant.now())),
                new PackageKey("Maven", PG, "42.7.12"), List.of()), Set.of()));

        var decision = planner.decide(List.of(finding("GHSA-old", "42.7.3", "42.7.11")));

        assertThat(decision.targets()).singleElement().satisfies(t -> {
            assertThat(t.toVersion()).isEqualTo("42.7.12");
            assertThat(t.evidence()).map(Evidence::label)
                    .anyMatch(l -> l.contains("Skipped 42.7.11 (GHSA-j92g-9f8w-j867)"));
        });
    }

    @Test
    void fallsBackToTheMinimalFixWhenOsvCannotBeAsked() {
        when(registry.versions("org.postgresql", "postgresql")).thenReturn(List.of("42.7.11", "42.7.12"));
        var k1 = new PackageKey("Maven", PG, "42.7.11");
        var k2 = new PackageKey("Maven", PG, "42.7.12");
        when(osv.queryAll(anyList())).thenReturn(new OsvClient.BatchOutcome(Map.of(), Set.of(k1, k2)));

        var decision = planner.decide(List.of(finding("GHSA-old", "42.7.3", "42.7.11")));

        assertThat(decision.targets()).singleElement().satisfies(t -> {
            assertThat(t.toVersion()).isEqualTo("42.7.11");
            assertThat(t.evidence()).map(Evidence::label).anyMatch(l -> l.contains("verifier re-checks"));
        });
    }
}
