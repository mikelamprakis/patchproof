package dev.patchproof.repair;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Replays recorded model answers so the demo and the tests run offline, with no API key. The fixture holds
 * scenarios; the first whose {@code whenPromptContains} occurs in the prompt answers, turn by turn, with the
 * recorded attempt for that attempt number. A prompt no scenario matches gets "no edits".
 *
 * <pre>{"scenarios": [{"name": "...", "whenPromptContains": "...",
 *     "attempts": [[{"text": "...", "calls": [{"name": "read_file", "input": {"path": "..."}}]}, {"text": "done"}]]}]}</pre>
 */
final class RecordedRepairModel implements RepairModel {

    private record Scenario(String name, String match, List<List<JsonNode>> attempts) {}

    private final Path file;
    private final ObjectMapper json;

    RecordedRepairModel(Path file, ObjectMapper json) {
        this.file = file;
        this.json = json;
    }

    @Override
    public String describe() {
        return "recorded answers (" + file.getFileName() + ")";
    }

    @Override
    public Conversation start(Request request) {
        List<JsonNode> turns = scenarios().stream()
                .filter(s -> request.prompt().contains(s.match()))
                .findFirst()
                .map(s -> s.attempts().size() >= request.attempt() ? s.attempts().get(request.attempt() - 1) : List.<JsonNode>of())
                .orElse(List.of());
        int[] next = {0};
        return results -> {
            if (next[0] >= turns.size()) {
                return new Turn("No recorded answer for this attempt.", List.of(), "end_turn");
            }
            JsonNode turn = turns.get(next[0]++);
            List<ToolCall> calls = new ArrayList<>();
            int i = 0;
            for (JsonNode c : turn.path("calls")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> input = json.convertValue(c.path("input"), Map.class);
                calls.add(new ToolCall("recorded_" + request.attempt() + "_" + next[0] + "_" + (i++),
                        c.path("name").asString(), input));
            }
            return new Turn(turn.path("text").asString(""), calls, calls.isEmpty() ? "end_turn" : "tool_use");
        };
    }

    private List<Scenario> scenarios() {
        try {
            JsonNode root = json.readTree(Files.readString(file));
            List<Scenario> out = new ArrayList<>();
            for (JsonNode s : root.path("scenarios")) {
                List<List<JsonNode>> attempts = new ArrayList<>();
                for (JsonNode a : s.path("attempts")) {
                    List<JsonNode> turns = new ArrayList<>();
                    a.forEach(turns::add);
                    attempts.add(turns);
                }
                out.add(new Scenario(s.path("name").asString(), s.path("whenPromptContains").asString(), attempts));
            }
            return out;
        } catch (IOException e) {
            throw new IllegalStateException("cannot read recorded repair answers " + file + ": " + e.getMessage(), e);
        }
    }
}
