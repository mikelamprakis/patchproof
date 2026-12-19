package dev.patchproof.repair;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.patchproof.config.PatchProofProperties;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class RepairSettingsTest {

    @TempDir Path data;
    final JsonMapper json = JsonMapper.builder().build();

    @Test
    void storesTheSettingsOwnerOnlySwitchesAtOnceAndNeverHandsTheKeyBack() throws Exception {
        var settings = settings("none");
        assertThat(settings.repairer().available()).isFalse();
        assertThat(settings.storable()).isTrue();

        settings.save(new RepairSettings.Update("openai", "qwen3-coder", "http://localhost:11434/v1", null, "sk-test-123",
                2, 10, 40));

        assertThat(settings.repairer().available()).isTrue();
        assertThat(settings.repairer().provider()).isEqualTo("qwen3-coder (OpenAI-compatible, localhost:11434)");
        assertThat(settings.active().settings().maxAttempts()).isEqualTo(2);
        assertThat(settings.active().settings().timeLimit()).isEqualTo(Duration.ofMinutes(10));
        assertThat(settings.keySaved()).isTrue();
        assertThat(settings.storedWithoutKey().apiKey()).isNull();
        Path file = data.resolve("repair.json");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-------");

        // A restart reads it back.
        var again = settings("none");
        assertThat(again.repairer().provider()).contains("qwen3-coder");
        assertThat(again.keySaved()).isTrue();

        // Saving without a key keeps it; a new server drops it, so it is never sent somewhere else.
        again.save(new RepairSettings.Update("openai", "qwen3-coder", "http://localhost:11434/v1", null, null, 3, null, null));
        assertThat(again.keySaved()).isTrue();
        again.save(new RepairSettings.Update("openai", "qwen3-coder", "https://openrouter.ai/api/v1", null, null, 3, null, null));
        assertThat(again.keySaved()).isFalse();

        // "" removes it; "none" switches the repair off.
        again.save(new RepairSettings.Update("openai", "qwen3-coder", "https://openrouter.ai/api/v1", null, "sk-2", null, null, null));
        again.save(new RepairSettings.Update("openai", "qwen3-coder", "https://openrouter.ai/api/v1", null, "", null, null, null));
        assertThat(again.keySaved()).isFalse();
        again.save(new RepairSettings.Update("none", null, null, null, null, null, null, null));
        assertThat(again.repairer().available()).isFalse();
    }

    @Test
    void refusesUnusableSettingsWithoutStoringThem() {
        var settings = settings("none");
        assertThatThrownBy(() -> settings.save(new RepairSettings.Update("openai", null, null, null, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("model name");
        assertThatThrownBy(() -> settings.save(new RepairSettings.Update("openai", "m", "ftp://x", null, null, null, null, null)))
                .hasMessageContaining("http");
        assertThatThrownBy(() -> settings.save(new RepairSettings.Update("openai", "m", "https://u:p@x.example", null, null, null, null, null)))
                .hasMessageContaining("key field");
        assertThatThrownBy(() -> settings.save(new RepairSettings.Update("openai", "m", null, null, null, 9, null, null)))
                .hasMessageContaining("between 1 and 5");
        assertThatThrownBy(() -> settings.save(new RepairSettings.Update("other", null, null, null, null, null, null, null)))
                .hasMessageContaining("provider");
        assertThat(Files.exists(data.resolve("repair.json"))).isFalse();
    }

    @Test
    void theConfigurationFileWinsAndMakesItReadOnly() {
        var settings = settings("recorded");
        assertThat(settings.fromConfig()).isTrue();
        assertThat(settings.storable()).isFalse();
        assertThat(settings.active().source()).isEqualTo("config");
        assertThatThrownBy(() -> settings.save(new RepairSettings.Update("none", null, null, null, null, null, null, null)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("configuration file");
    }

    @Test
    void unusableStoredSettingsLeaveTheRepairOffWithAReason() throws Exception {
        Files.writeString(data.resolve("repair.json"), "{\"provider\":\"openai\"}");
        var settings = settings("none");
        assertThat(settings.repairer().available()).isFalse();
        assertThat(settings.active().problem()).contains("model name");
    }

    private RepairSettings settings(String provider) {
        var repair = new PatchProofProperties.Repair(provider, null, "high", null, 3, Duration.ofMinutes(15), 12, 60,
                100_000, "src/test/fixtures/repair/recorded.json", null);
        var props = new PatchProofProperties(null, null, data.toString(), null, null, null, null, null, null, null, null,
                null, repair, null);
        return new RepairSettings(props, json);
    }
}
