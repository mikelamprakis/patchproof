package dev.patchproof.repair;

import dev.patchproof.config.PatchProofProperties;
import java.nio.file.Path;
import tools.jackson.databind.ObjectMapper;

/** Builds the model a repair talks to from its settings. Null when the repair is switched off. */
public final class RepairModels {

    public static final String NONE = "none";
    public static final String ANTHROPIC = "anthropic";
    public static final String OPENAI = "openai";

    private RepairModels() {}

    /** @throws IllegalArgumentException with a message an operator can act on, when the settings are unusable */
    public static RepairModel create(PatchProofProperties.Repair s, ObjectMapper json) {
        String provider = s.provider() == null ? NONE : s.provider().strip();
        try {
            return switch (provider) {
                case ANTHROPIC -> new AnthropicRepairModel(s.apiKey(), s.model(), s.effort());
                case OPENAI -> new OpenAiCompatibleRepairModel(s.baseUrl(), s.apiKey(), s.model(), json);
                case "recorded" -> new RecordedRepairModel(Path.of(s.recordedFile()).toAbsolutePath().normalize(), json);
                case NONE, "" -> null;
                default -> throw new IllegalArgumentException("The provider must be none, anthropic or openai");
            };
        } catch (IllegalStateException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }
}
