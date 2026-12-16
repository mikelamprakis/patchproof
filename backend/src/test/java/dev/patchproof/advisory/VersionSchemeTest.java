package dev.patchproof.advisory;

import static dev.patchproof.advisory.VersionScheme.PEP440;
import static dev.patchproof.advisory.VersionScheme.SEMVER;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class VersionSchemeTest {

    private static void ordered(VersionScheme scheme, String... versions) {
        List<String> shuffled = new ArrayList<>(List.of(versions));
        Collections.shuffle(shuffled);
        shuffled.sort(scheme);
        assertThat(shuffled).containsExactly(versions);
    }

    @Test
    void semverFollowsItsOwnPrecedenceExample() {
        ordered(SEMVER, "1.0.0-alpha", "1.0.0-alpha.1", "1.0.0-alpha.beta", "1.0.0-beta", "1.0.0-beta.2", "1.0.0-beta.11",
                "1.0.0-rc.1", "1.0.0", "1.9.0", "1.10.0");
        assertThat(SEMVER.compare("1.0.0+build1", "v1.0.0")).isZero();
        assertThat(SEMVER.prerelease("5.0.0-next.3")).isTrue();
        assertThat(SEMVER.prerelease("4.18.0")).isFalse();
    }

    @Test
    void pep440FollowsItsOwnOrderingExample() {
        ordered(PEP440, "1.dev0", "1.0.dev456", "1.0a1", "1.0a2.dev456", "1.0a12.dev456", "1.0a12", "1.0b1.dev456", "1.0b2",
                "1.0b2.post345.dev456", "1.0b2.post345", "1.0rc1.dev456", "1.0rc1", "1.0", "1.0+abc.5", "1.0+abc.7", "1.0+5",
                "1.0.post456.dev34", "1.0.post456", "1.0.15", "1.1.dev1", "1!0.1");
        assertThat(PEP440.compare("2.0", "2.0.0")).isZero();
        assertThat(PEP440.compare("1.0-1", "1.0.post1")).isZero();
        assertThat(PEP440.prerelease("3.2.0rc1")).isTrue();
        assertThat(PEP440.prerelease("3.2.0.post1")).isFalse();
    }

    @Test
    void rangesUseTheEcosystemOfTheAdvisory() {
        var json = JsonMapper.builder().build();
        var npm = json.readTree("""
                {"package":{"ecosystem":"npm","name":"a"},"ranges":[{"type":"SEMVER","events":[{"introduced":"0"},{"fixed":"2.0.0"}]}]}""");
        assertThat(OsvRangeEvaluator.affects(npm, "2.0.0-rc.1")).isTrue();
        assertThat(OsvRangeEvaluator.affects(npm, "2.0.0")).isFalse();
        var pypi = json.readTree("""
                {"package":{"ecosystem":"PyPI","name":"a"},"ranges":[{"type":"ECOSYSTEM","events":[{"introduced":"1.0"},{"fixed":"1.4"}]}]}""");
        assertThat(OsvRangeEvaluator.affects(pypi, "1.4.dev1")).isTrue();
        assertThat(OsvRangeEvaluator.affects(pypi, "1.4.0")).isFalse();
        assertThat(OsvRangeEvaluator.applicableFixes(pypi, "1.3.post2")).containsExactly("1.4");
    }
}
