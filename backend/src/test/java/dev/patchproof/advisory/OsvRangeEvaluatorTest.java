package dev.patchproof.advisory;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class OsvRangeEvaluatorTest {

    private final JsonMapper json = JsonMapper.builder().build();

    private JsonNode affected(String ranges) {
        return json.readTree("{\"package\":{\"ecosystem\":\"Maven\",\"name\":\"g:a\"},\"ranges\":" + ranges + "}");
    }

    @Test
    void introducedFixedRange() {
        JsonNode a = affected("[{\"type\":\"ECOSYSTEM\",\"events\":[{\"introduced\":\"1.5\"},{\"fixed\":\"1.10.0\"}]}]");
        assertThat(OsvRangeEvaluator.affects(a, "1.4")).isFalse();
        assertThat(OsvRangeEvaluator.affects(a, "1.5")).isTrue();
        assertThat(OsvRangeEvaluator.affects(a, "1.9")).isTrue();     // Maven ordering: 1.9 < 1.10.0
        assertThat(OsvRangeEvaluator.affects(a, "1.10.0")).isFalse();
        assertThat(OsvRangeEvaluator.applicableFixes(a, "1.9")).containsExactly("1.10.0");
    }

    @Test
    void multipleReleaseLinesPickTheFixForTheContainingLine() {
        JsonNode a = affected("""
                [{"type":"ECOSYSTEM","events":[{"introduced":"0"},{"fixed":"2.12.7.1"},
                                                {"introduced":"2.13.0"},{"fixed":"2.13.4.2"}]}]""");
        assertThat(OsvRangeEvaluator.applicableFixes(a, "2.12.3")).containsExactly("2.12.7.1");
        assertThat(OsvRangeEvaluator.applicableFixes(a, "2.13.4")).containsExactly("2.13.4.2");
        assertThat(OsvRangeEvaluator.affects(a, "2.12.7.1")).isFalse();
        assertThat(OsvRangeEvaluator.affects(a, "2.14.0")).isFalse();
    }

    @Test
    void lastAffectedMeansNoFixYet() {
        JsonNode a = affected("[{\"type\":\"ECOSYSTEM\",\"events\":[{\"introduced\":\"0\"},{\"last_affected\":\"3.2\"}]}]");
        assertThat(OsvRangeEvaluator.affects(a, "3.2")).isTrue();
        assertThat(OsvRangeEvaluator.affects(a, "3.3")).isFalse();
        assertThat(OsvRangeEvaluator.applicableFixes(a, "3.1")).isEmpty();
    }

    @Test
    void explicitVersionListAndGitRangesIgnored() {
        JsonNode a = json.readTree("""
                {"package":{"ecosystem":"Maven","name":"g:a"},"versions":["7.7"],
                 "ranges":[{"type":"GIT","repo":"x","events":[{"introduced":"0"}]}]}""");
        assertThat(OsvRangeEvaluator.affects(a, "7.7")).isTrue();
        assertThat(OsvRangeEvaluator.affects(a, "7.8")).isFalse();
    }
}
