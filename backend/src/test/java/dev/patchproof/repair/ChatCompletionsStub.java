package dev.patchproof.repair;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** A local server that answers /v1/chat/completions with scripted responses and records every request. */
final class ChatCompletionsStub implements AutoCloseable {

    record Received(String authorization, Map<String, Object> body) {}

    static final ObjectMapper JSON = JsonMapper.builder().build();

    final List<Received> requests = new ArrayList<>();
    private final Deque<Object[]> replies = new ArrayDeque<>();
    private final HttpServer server;

    ChatCompletionsStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> body = JSON.readValue(exchange.getRequestBody().readAllBytes(), Map.class);
            synchronized (this) {
                requests.add(new Received(exchange.getRequestHeaders().getFirst("Authorization"), body));
            }
            Object[] reply = replies.isEmpty() ? new Object[] {500, Map.of("error", Map.of("message", "no reply scripted"))}
                    : replies.poll();
            byte[] out = JSON.writeValueAsBytes(reply[1]);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders((int) reply[0], out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
    }

    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/";
    }

    ChatCompletionsStub reply(int status, Object body) {
        replies.add(new Object[] {status, body});
        return this;
    }

    /** A choice whose message calls the given tools; each call is {name, argumentsJson}. */
    ChatCompletionsStub calls(String text, String[]... calls) {
        List<Object> toolCalls = new ArrayList<>();
        for (int i = 0; i < calls.length; i++) {
            toolCalls.add(Map.of("id", "call_" + replies.size() + "_" + i, "type", "function",
                    "function", Map.of("name", calls[i][0], "arguments", calls[i][1])));
        }
        java.util.LinkedHashMap<String, Object> message = new java.util.LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("content", text);
        message.put("tool_calls", toolCalls);
        return reply(200, Map.of("choices", List.of(Map.of("index", 0, "message", message, "finish_reason", "tool_calls"))));
    }

    ChatCompletionsStub done(String text) {
        return reply(200, Map.of("choices", List.of(Map.of("index", 0,
                "message", Map.of("role", "assistant", "content", text), "finish_reason", "stop"))));
    }

    static String args(Object... keyValues) {
        java.util.LinkedHashMap<String, Object> map = new java.util.LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) map.put((String) keyValues[i], keyValues[i + 1]);
        return JSON.writeValueAsString(map);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
