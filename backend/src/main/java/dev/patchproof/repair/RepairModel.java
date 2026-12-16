package dev.patchproof.repair;

import java.util.List;
import java.util.Map;

/**
 * A model that proposes small code edits for a broken build. It only answers with tool calls; the repair loop
 * decides whether each call is allowed, carries it out, and runs the build itself.
 */
public interface RepairModel {

    /** For reports, e.g. "Claude (claude-opus-5-5)" or "gpt-5.2 (OpenAI-compatible, api.openai.com)". */
    String describe();

    /** Starts one repair attempt: a fresh conversation with the system prompt, the task and the tools. */
    Conversation start(Request request);

    record Request(String system, String prompt, List<ToolSpec> tools, int attempt) {}

    /** A tool the model may call. schema is a JSON schema object for its input. */
    record ToolSpec(String name, String description, Map<String, Object> properties, List<String> required) {}

    interface Conversation {
        /** Sends the results of the previous turn's calls (empty on the first turn) and returns the next turn. */
        Turn next(List<ToolResult> results);
    }

    record ToolCall(String id, String name, Map<String, Object> input) {}

    /** stopReason: end_turn, tool_use, max_tokens, refusal, ... calls is empty when the model is done. */
    record Turn(String text, List<ToolCall> calls, String stopReason) {}

    record ToolResult(String callId, String content, boolean error) {}
}
