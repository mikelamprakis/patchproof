package dev.patchproof.repair;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.ObjectMapper;

/**
 * Any server that speaks the OpenAI Chat Completions API with function calling: OpenAI itself, gateways such as
 * OpenRouter, Groq or Together, Gemini's OpenAI-compatible endpoint, and local servers such as Ollama, LM Studio or
 * vLLM. Plain HTTP, so it needs no vendor SDK. Like the Claude provider it only relays tool calls; the repair loop
 * checks and runs them.
 */
final class OpenAiCompatibleRepairModel implements RepairModel {

    static final String OPENAI = "https://api.openai.com/v1";
    private static final Duration REQUEST_TIMEOUT = Duration.ofMinutes(5);

    private final URI endpoint;
    private final String host;
    private final String apiKey;
    private final String model;
    private final ObjectMapper json;
    private final HttpClient http;

    OpenAiCompatibleRepairModel(String baseUrl, String apiKey, String model, ObjectMapper json) {
        if (model == null || model.isBlank()) {
            throw new IllegalStateException("The openai repair provider needs a model: set patchproof.repair.model "
                    + "(PATCHPROOF_REPAIR_MODEL), for example gpt-5.2 or qwen3-coder");
        }
        String base = baseUrl == null || baseUrl.isBlank() ? OPENAI : baseUrl.strip();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        this.endpoint = URI.create(base + "/chat/completions");
        if (endpoint.getHost() == null || !List.of("http", "https").contains(endpoint.getScheme())) {
            throw new IllegalStateException("patchproof.repair.base-url must be an http(s) URL such as " + OPENAI);
        }
        this.host = endpoint.getHost() + (endpoint.getPort() > 0 ? ":" + endpoint.getPort() : "");
        // OPENAI_API_KEY is only ever sent to OpenAI itself, never to another server the base URL points at.
        String key = apiKey;
        if ((key == null || key.isBlank()) && "api.openai.com".equals(endpoint.getHost())) key = System.getenv("OPENAI_API_KEY");
        this.apiKey = key == null || key.isBlank() ? null : key.strip();
        this.model = model.strip();
        this.json = json;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    }

    @Override
    public String describe() {
        return model + " (OpenAI-compatible, " + host + ")";
    }

    @Override
    public Conversation start(Request request) {
        List<Object> tools = request.tools().stream().<Object>map(OpenAiCompatibleRepairModel::tool).toList();
        List<Object> history = new ArrayList<>();
        history.add(Map.of("role", "system", "content", request.system()));
        history.add(Map.of("role", "user", "content", request.prompt()));
        return results -> {
            for (ToolResult r : results) {
                history.add(Map.of("role", "tool", "tool_call_id", r.callId(),
                        "content", r.error() ? "Error: " + r.content() : r.content()));
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", model);
            body.put("messages", history);
            body.put("tools", tools);
            Map<String, Object> response = post(body);

            Map<String, Object> choice = first(response.get("choices"));
            if (choice == null) throw new IllegalStateException("The model API returned no choices");
            Map<String, Object> message = map(choice.get("message"));
            String text = message.get("content") instanceof String s ? s.strip() : "";
            List<ToolCall> calls = new ArrayList<>();
            List<Object> echoed = new ArrayList<>();
            if (message.get("tool_calls") instanceof List<?> list) {
                for (Object item : list) {
                    Map<String, Object> call = map(item);
                    Map<String, Object> function = map(call.get("function"));
                    String id = call.get("id") instanceof String s && !s.isBlank() ? s : "call_" + calls.size();
                    String name = String.valueOf(function.getOrDefault("name", ""));
                    Object args = function.get("arguments");
                    String argsText = args instanceof String s ? s : json.writeValueAsString(args == null ? Map.of() : args);
                    calls.add(new ToolCall(id, name, arguments(args)));
                    echoed.add(Map.of("id", id, "type", "function",
                            "function", Map.of("name", name, "arguments", argsText)));
                }
            }
            // Keep only the standard fields; some servers reject their own extensions when they are sent back.
            Map<String, Object> assistant = new LinkedHashMap<>();
            assistant.put("role", "assistant");
            assistant.put("content", text.isEmpty() ? null : text);
            if (!echoed.isEmpty()) assistant.put("tool_calls", echoed);
            history.add(assistant);

            String refusal = message.get("refusal") instanceof String s && !s.isBlank() ? s.strip() : null;
            if (text.isEmpty() && refusal != null) text = refusal;
            String stop = refusal != null && calls.isEmpty() ? "refusal" : stopReason(choice.get("finish_reason"));
            return new Turn(text, calls, stop);
        };
    }

    private Map<String, Object> post(Map<String, Object> body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(endpoint)
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body), StandardCharsets.UTF_8));
        if (apiKey != null) request.header("Authorization", "Bearer " + apiKey);
        HttpResponse<String> response;
        try {
            response = http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("Could not reach the model API at " + host + " (" + e.getClass().getSimpleName() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for the model API");
        }
        int status = response.statusCode();
        if (status == 401 || status == 403) {
            throw new IllegalStateException("The model API at " + host + " refused the credentials (HTTP " + status
                    + "); check PATCHPROOF_REPAIR_API_KEY");
        }
        if (status / 100 != 2) {
            throw new IllegalStateException("The model API at " + host + " returned HTTP " + status + errorDetail(response.body()));
        }
        try {
            return map(json.readValue(response.body(), Map.class));
        } catch (RuntimeException e) {
            throw new IllegalStateException("The model API at " + host + " returned a response that is not JSON");
        }
    }

    /** The provider's own error message, shortened, with anything that looks like a key removed. */
    private String errorDetail(String body) {
        try {
            Object error = map(json.readValue(body, Map.class)).get("error");
            Object message = error instanceof Map<?, ?> m ? m.get("message") : error;
            if (message == null) return "";
            String text = String.valueOf(message).replaceAll("(sk|key|rk)-[A-Za-z0-9_*.-]{6,}", "[redacted]").strip();
            return ": " + (text.length() > 200 ? text.substring(0, 200) + "…" : text);
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static Map<String, Object> tool(ToolSpec spec) {
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("type", "object");
        parameters.put("properties", spec.properties());
        parameters.put("required", spec.required());
        parameters.put("additionalProperties", false);
        return Map.of("type", "function", "function",
                Map.of("name", spec.name(), "description", spec.description(), "parameters", parameters));
    }

    /** Arguments arrive as a JSON string (OpenAI) or an object (some local servers). Invalid JSON gives no input. */
    private Map<String, Object> arguments(Object args) {
        try {
            if (args instanceof String s) return s.isBlank() ? Map.of() : new LinkedHashMap<>(map(json.readValue(s, Map.class)));
            return new LinkedHashMap<>(map(args));
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private static String stopReason(Object finish) {
        return switch (finish == null ? "" : String.valueOf(finish)) {
            case "tool_calls", "function_call" -> "tool_use";
            case "stop" -> "end_turn";
            case "length" -> "max_tokens";
            case "content_filter" -> "refusal";
            case "" -> "unknown";
            default -> String.valueOf(finish);
        };
    }

    private static Map<String, Object> first(Object list) {
        return list instanceof List<?> l && !l.isEmpty() ? map(l.get(0)) : null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }
}
