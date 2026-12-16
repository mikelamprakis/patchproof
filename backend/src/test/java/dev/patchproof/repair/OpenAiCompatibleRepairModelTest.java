package dev.patchproof.repair;

import static dev.patchproof.repair.ChatCompletionsStub.args;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The OpenAI-compatible provider's wire format: tools out, tool calls in, results back, errors without secrets. */
class OpenAiCompatibleRepairModelTest {

    static final RepairModel.Request REQUEST = new RepairModel.Request("system text", "fix the build",
            BuildRepairer.TOOLS, 1);

    @Test
    void relaysToolCallsAndSendsTheResultsBack() throws Exception {
        try (var stub = new ChatCompletionsStub()) {
            stub.calls("Reading first.", new String[] {"read_file", args("path", "src/A.java")})
                    .done("All done.");
            var model = new OpenAiCompatibleRepairModel(stub.baseUrl(), "test-key", "some-model", ChatCompletionsStub.JSON);
            assertThat(model.describe()).isEqualTo("some-model (OpenAI-compatible, 127.0.0.1:" + stub.baseUrl().split(":")[2].split("/")[0] + ")");

            var conversation = model.start(REQUEST);
            var first = conversation.next(List.of());
            assertThat(first.stopReason()).isEqualTo("tool_use");
            assertThat(first.text()).isEqualTo("Reading first.");
            assertThat(first.calls()).hasSize(1);
            assertThat(first.calls().getFirst().name()).isEqualTo("read_file");
            assertThat(first.calls().getFirst().input()).isEqualTo(Map.of("path", "src/A.java"));

            var second = conversation.next(List.of(new RepairModel.ToolResult(first.calls().getFirst().id(), "class A {}", false)));
            assertThat(second.calls()).isEmpty();
            assertThat(second.stopReason()).isEqualTo("end_turn");
            assertThat(second.text()).isEqualTo("All done.");

            var sent = stub.requests.get(0);
            assertThat(sent.authorization()).isEqualTo("Bearer test-key");
            assertThat(sent.body().get("model")).isEqualTo("some-model");
            assertThat(sent.body().toString()).contains("read_file", "replace_in_file", "additionalProperties=false");
            List<?> messages = (List<?>) stub.requests.get(1).body().get("messages");
            assertThat(messages).hasSize(4);
            assertThat(messages.get(0).toString()).contains("role=system", "system text");
            assertThat(messages.get(2).toString()).contains("role=assistant", "tool_calls", "read_file", "call_0_0");
            assertThat(messages.get(3)).isEqualTo(Map.of("role", "tool", "tool_call_id", "call_0_0", "content", "class A {}"));
        }
    }

    @Test
    void acceptsObjectArgumentsAndMissingIdsFromLocalServersAndSendsNoKeyWhenNoneIsSet() throws Exception {
        try (var stub = new ChatCompletionsStub()) {
            stub.reply(200, Map.of("choices", List.of(Map.of("message", Map.of("role", "assistant", "content", "",
                    "tool_calls", List.of(Map.of("type", "function", "function",
                            Map.of("name", "read_file", "arguments", Map.of("path", "B.java"))))),
                    "finish_reason", "stop"))));
            var model = new OpenAiCompatibleRepairModel(stub.baseUrl(), null, "qwen3-coder", ChatCompletionsStub.JSON);

            var turn = model.start(REQUEST).next(List.of());

            assertThat(turn.calls()).singleElement().satisfies(c -> {
                assertThat(c.id()).isEqualTo("call_0");
                assertThat(c.input()).isEqualTo(Map.of("path", "B.java"));
            });
            assertThat(stub.requests.getFirst().authorization()).isNull();
        }
    }

    @Test
    void reportsRefusalsAndErrorsWithoutLeakingTheKey() throws Exception {
        try (var stub = new ChatCompletionsStub()) {
            stub.reply(200, Map.of("choices", List.of(Map.of("message",
                            Map.of("role", "assistant", "refusal", "I can't help with that."), "finish_reason", "stop"))))
                    .reply(401, Map.of("error", Map.of("message", "Incorrect API key provided: sk-abcdef123456")))
                    .reply(429, Map.of("error", Map.of("message", "Rate limit reached for key-zz99887766 slow down")));
            var model = new OpenAiCompatibleRepairModel(stub.baseUrl(), "sk-abcdef123456", "m", ChatCompletionsStub.JSON);

            var refused = model.start(REQUEST).next(List.of());
            assertThat(refused.stopReason()).isEqualTo("refusal");
            assertThat(refused.text()).isEqualTo("I can't help with that.");

            assertThatThrownBy(() -> model.start(REQUEST).next(List.of()))
                    .hasMessageContaining("refused the credentials (HTTP 401)")
                    .hasMessageNotContaining("abcdef");
            assertThatThrownBy(() -> model.start(REQUEST).next(List.of()))
                    .hasMessageContaining("HTTP 429: Rate limit reached for [redacted] slow down");
        }
    }

    @Test
    void needsAModelAndAnHttpUrl() {
        assertThatThrownBy(() -> new OpenAiCompatibleRepairModel(null, null, " ", ChatCompletionsStub.JSON))
                .hasMessageContaining("PATCHPROOF_REPAIR_MODEL");
        assertThatThrownBy(() -> new OpenAiCompatibleRepairModel("file:///etc", null, "m", ChatCompletionsStub.JSON))
                .hasMessageContaining("http(s) URL");
        assertThat(new OpenAiCompatibleRepairModel(null, "k", "gpt-x", ChatCompletionsStub.JSON).describe())
                .isEqualTo("gpt-x (OpenAI-compatible, api.openai.com)");
    }
}
