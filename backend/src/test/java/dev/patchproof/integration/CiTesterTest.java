package dev.patchproof.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.integration.IntegrationModel.Ci;
import dev.patchproof.integration.IntegrationModel.Config;
import dev.patchproof.integration.IntegrationModel.Expectation;
import dev.patchproof.integration.IntegrationModel.Handshake;
import dev.patchproof.integration.IntegrationModel.Result;
import dev.patchproof.integration.IntegrationModel.Service;
import dev.patchproof.scm.GitHubActions;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

class CiTesterTest {

    private static final String SHA = "a".repeat(40);
    private static final String GOOD = "{\"services\":{\"orders\":{\"commit\":\"" + SHA + "\",\"sha256\":\"" + "b".repeat(64)
            + "\",\"artifact\":\"orders.jar\"}},\"handshakes\":[{\"name\":\"price\",\"status\":200,\"body\":\"{\\\"total\\\":1}\",\"durationMs\":5}]}";

    @TempDir Path tmp;
    private final GitHubActions actions = mock(GitHubActions.class);
    private final CurrentVersions current = mock(CurrentVersions.class);
    private CiTester tester;

    @BeforeEach
    void setUp() {
        PatchProofProperties props = mock(PatchProofProperties.class);
        when(props.integration()).thenReturn(new PatchProofProperties.Integration(null, "1", "1m", null, null, null, Duration.ofMillis(1)));
        when(current.repository(anyLong())).thenReturn(new CurrentVersions.Repo(1, "acme/orders", null, java.util.List.of(), SHA));
        when(actions.dispatch(anyString(), anyString(), anyString(), any())).thenReturn(new GitHubActions.Run(42, "https://github.example/run/42"));
        when(actions.failedSteps(anyString(), anyLong())).thenReturn(List.of("integration / Start the services"));
        tester = new CiTester(actions, current, mock(JdbcClient.class, RETURNS_DEEP_STUBS), JsonMapper.builder().build(), props);
    }

    @Test
    void judgesTheAnswersItself() {
        Result r = run("success", GOOD);
        assertThat(r.status()).isEqualTo("PASSED");
        assertThat(r.services().getFirst().sha256()).isEqualTo("b".repeat(64));
        assertThat(r.ci().runId()).isEqualTo(42);
        // A green workflow does not hide a wrong answer.
        Result wrong = run("success", GOOD.replace("\\\"total\\\":1", "\\\"total\\\":2"));
        assertThat(wrong.status()).isEqualTo("FAILED");
        assertThat(wrong.failedStage()).isEqualTo("handshake");
    }

    @Test
    void sendsTheRequestsButNotTheExpectations() {
        run("success", GOOD);
        ArgumentCaptor<Map<String, String>> inputs = ArgumentCaptor.captor();
        verify(actions).dispatch(anyString(), anyString(), anyString(), inputs.capture());
        assertThat(inputs.getValue()).containsOnlyKeys("patchproof_run", "services", "handshakes");
        assertThat(inputs.getValue().get("services")).contains(SHA, "acme/orders");
        assertThat(inputs.getValue().get("handshakes")).contains("/total").doesNotContain("EQUALS", "expectedStatus");
    }

    @Test
    void neverPassesWithoutProof() {
        assertThat(run("success", null)).extracting(Result::status, Result::failedStage).containsExactly("BLOCKED", "results");
        assertThat(run("success", "<html>").status()).isEqualTo("BLOCKED");
        Result other = run("success", GOOD.replace(SHA, "c".repeat(40)));
        assertThat(other.status()).isEqualTo("BLOCKED");
        assertThat(other.note()).isEqualTo("The workflow tested commit cccccccccccc of orders instead of aaaaaaaaaaaa.");
        assertThat(run("cancelled", GOOD).status()).isEqualTo("BLOCKED");
        Result failed = run("failure", null);
        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(failed.note()).isEqualTo("The workflow failed at: integration / Start the services.");
        assertThat(failed.checks().getFirst().status()).isEqualTo("NOT_RUN");
    }

    @Test
    void cancelsAWorkflowThatTakesTooLong() {
        when(actions.state(anyString(), anyLong())).thenReturn(new GitHubActions.State("in_progress", null));
        Result r = tester.once(request(0), null, System.nanoTime());
        assertThat(r.status()).isEqualTo("BLOCKED");
        assertThat(r.note()).contains("did not finish within 0 minutes");
        verify(actions).cancel("acme/orders", 42);
    }

    private Result run(String conclusion, String results) {
        when(actions.state(anyString(), anyLong())).thenReturn(new GitHubActions.State("completed", conclusion));
        when(actions.artifactFile(anyString(), anyLong(), anyString(), anyString()))
                .thenReturn(results == null ? null : results.getBytes(StandardCharsets.UTF_8));
        return tester.once(request(30), null, System.nanoTime());
    }

    private IntegrationTester.Request request(int minutes) {
        Config c = new Config(List.of(new Service("orders", 1, null, null, Map.of(), null)), List.of(),
                List.of(new Handshake("price", "orders", "GET", "/total", Map.of(), null, 200, List.of(new Expectation("total", "EQUALS", "1")))),
                null, null, null, new Ci(1, "e2e.yml", "main", minutes, true));
        return new IntegrationTester.Request(9, 1L, "Shop", 1, true, c, null, tmp.resolve("log"), () -> {});
    }
}
