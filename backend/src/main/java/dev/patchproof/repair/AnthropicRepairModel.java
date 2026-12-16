package dev.patchproof.repair;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.models.messages.ContentBlock;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolResultBlockParam;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Claude through the official Java SDK. Each attempt is a manual tool-use loop: the history keeps every assistant
 * message exactly as returned (thinking blocks included) and the tool results go back in one user message.
 * Refusals use the API's server-side fallback, so a declined request is retried on another model.
 */
final class AnthropicRepairModel implements RepairModel {

    private final AnthropicClient client;
    private final String model;
    private final OutputConfig.Effort effort;

    AnthropicRepairModel(String apiKey, String model, String effort) {
        this.client = apiKey == null || apiKey.isBlank() ? AnthropicOkHttpClient.fromEnv()
                : AnthropicOkHttpClient.builder().apiKey(apiKey).build();
        this.model = model == null || model.isBlank() ? "claude-opus-5-5" : model;
        this.effort = OutputConfig.Effort.of(effort);
    }

    @Override
    public String describe() {
        return "Claude (" + model + ")";
    }

    @Override
    public Conversation start(Request request) {
        List<Tool> tools = request.tools().stream().map(AnthropicRepairModel::tool).toList();
        List<MessageParam> history = new ArrayList<>();
        history.add(MessageParam.ofUser(request.prompt()));
        return results -> {
            if (!results.isEmpty()) {
                history.add(MessageParam.ofUserOfContentBlockParams(results.stream()
                        .map(r -> ContentBlockParam.ofToolResult(ToolResultBlockParam.builder()
                                .toolUseId(r.callId()).content(r.content()).isError(r.error()).build()))
                        .toList()));
            }
            MessageCreateParams.Builder params = MessageCreateParams.builder()
                    .model(model)
                    .maxTokens(16000L)
                    .system(request.system())
                    .messages(history)
                    .outputConfig(OutputConfig.builder().effort(effort).build())
                    // Server-side refusal fallback (beta): a declined request is answered by a fallback model.
                    .putAdditionalHeader("anthropic-beta", "server-side-fallback-2026-07-01")
                    .putAdditionalBodyProperty("fallbacks", JsonValue.from("default"));
            tools.forEach(params::addTool);
            Message response = client.messages().create(params.build());
            history.add(response.toParam());

            StringBuilder text = new StringBuilder();
            List<ToolCall> calls = new ArrayList<>();
            for (ContentBlock block : response.content()) {
                block.text().ifPresent(t -> text.append(t.text()));
                block.toolUse().ifPresent(u -> calls.add(new ToolCall(u.id(), u.name(), input(u._input()))));
            }
            String stop = response.stopReason().map(Object::toString).orElse("unknown");
            return new Turn(text.toString().strip(), calls, stop);
        };
    }

    private static Tool tool(ToolSpec spec) {
        Tool.InputSchema.Properties.Builder props = Tool.InputSchema.Properties.builder();
        spec.properties().forEach((k, v) -> props.putAdditionalProperty(k, JsonValue.from(v)));
        return Tool.builder()
                .name(spec.name())
                .description(spec.description())
                .strict(true)
                .inputSchema(Tool.InputSchema.builder()
                        .properties(props.build())
                        .required(spec.required())
                        .putAdditionalProperty("additionalProperties", JsonValue.from(false))
                        .build())
                .build();
    }

    /** Tool input as a map. Parsed, never string-matched; the loop validates every field before acting. */
    private static Map<String, Object> input(JsonValue value) {
        try {
            Map<String, Object> map = value.convert(new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
            return map == null ? Map.of() : new LinkedHashMap<>(map);
        } catch (RuntimeException e) {
            return Map.of();
        }
    }
}
