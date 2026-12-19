package dev.patchproof.repair;

import dev.patchproof.config.PatchProofProperties;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Which model the AI repair uses, and its limits. A provider in the configuration (patchproof.repair.provider) wins
 * and makes these settings read-only. Otherwise operators choose them in the dashboard; they are stored in
 * {@code <data-dir>/repair.json}, readable by the owner only like the GitHub App's keys, and take effect at once.
 * The API key is never handed back: the dashboard only learns whether one is saved.
 */
@Component
public class RepairSettings {

    private static final Logger log = LoggerFactory.getLogger(RepairSettings.class);
    static final List<String> EFFORTS = List.of("low", "medium", "high", "xhigh", "max");

    /** What is stored. apiKey is a secret. */
    public record Stored(String provider, String model, String baseUrl, String effort, String apiKey,
                         Integer maxAttempts, Integer timeLimitMinutes, Integer maxChangedLines) {}

    /**
     * A change from the dashboard. apiKey: null keeps the saved key, "" removes it. Changing the provider or the
     * server without a new key also removes it, so a key is never sent to a server it was not entered for.
     */
    public record Update(String provider, String model, String baseUrl, String effort, String apiKey,
                         Integer maxAttempts, Integer timeLimitMinutes, Integer maxChangedLines) {}

    /** source: config, dashboard, or null when nothing is set up. problem: why stored settings could not be used. */
    public record Active(BuildRepairer repairer, PatchProofProperties.Repair settings, String source, String problem) {}

    private final PatchProofProperties.Repair configured;
    private final ObjectMapper json;
    private final Path file;
    private final AtomicReference<Active> active = new AtomicReference<>();
    private volatile Stored stored;

    public RepairSettings(PatchProofProperties props, ObjectMapper json) {
        this.configured = props.repair();
        this.json = json;
        this.file = props.dataDir() == null || props.dataDir().isBlank() ? null : Path.of(props.dataDir()).resolve("repair.json");
        if (fromConfig()) {
            // A broken configuration stops the start, as before: the operator wrote it and should hear about it.
            active.set(new Active(new BuildRepairer(configured, RepairModels.create(configured, json)), configured, "config", null));
        } else {
            active.set(off(null));
            load();
        }
    }

    public boolean fromConfig() {
        return configured.provider() != null && !configured.provider().isBlank() && !RepairModels.NONE.equals(configured.provider());
    }

    /** Whether the dashboard can store settings (it needs a data folder). */
    public boolean storable() {
        return !fromConfig() && file != null;
    }

    public Active active() {
        return active.get();
    }

    public BuildRepairer repairer() {
        return active.get().repairer();
    }

    /** The stored settings without the key, for the dashboard. */
    public Stored storedWithoutKey() {
        Stored s = stored;
        return s == null ? null : new Stored(s.provider(), s.model(), s.baseUrl(), s.effort(), null,
                s.maxAttempts(), s.timeLimitMinutes(), s.maxChangedLines());
    }

    public boolean keySaved() {
        Stored s = stored;
        return s != null && s.apiKey() != null && !s.apiKey().isBlank();
    }

    /** Validates, stores and switches to the new settings. */
    public synchronized void save(Update u) {
        if (!storable()) {
            throw new IllegalStateException(fromConfig()
                    ? "AI repair is set in the configuration file (patchproof.repair), which takes precedence."
                    : "PatchProof has no data folder (patchproof.data-dir) to store the settings in.");
        }
        Stored next = merge(u);
        PatchProofProperties.Repair settings = effective(next);
        RepairModel model = RepairModels.create(settings, json);   // fails before anything is stored
        try {
            Files.createDirectories(file.getParent());
            write(file, json.writerWithDefaultPrettyPrinter().writeValueAsString(next));
        } catch (IOException e) {
            throw new IllegalStateException("cannot store the AI repair settings in " + file, e);
        }
        stored = next;
        active.set(model == null ? off(null) : new Active(new BuildRepairer(settings, model), settings, "dashboard", null));
        log.info("AI repair settings changed in the dashboard: {}", model == null ? "off" : model.describe());
    }

    /** The model the given (unsaved) settings would use, for "Test connection". Null when they switch it off. */
    public RepairModel probe(Update u) {
        if (!storable()) {
            PatchProofProperties.Repair s = active.get().settings();
            return RepairModels.create(s, json);
        }
        return RepairModels.create(effective(merge(u)), json);
    }

    Stored merge(Update u) {
        String provider = clean(u.provider()) == null ? RepairModels.NONE : clean(u.provider());
        if (!List.of(RepairModels.NONE, RepairModels.ANTHROPIC, RepairModels.OPENAI).contains(provider)) {
            throw new IllegalArgumentException("The provider must be none, anthropic or openai");
        }
        String baseUrl = RepairModels.OPENAI.equals(provider) ? clean(u.baseUrl()) : null;
        if (baseUrl != null) {
            URI uri;
            try {
                uri = URI.create(baseUrl);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("The server address is not a valid URL");
            }
            if (uri.getHost() == null || !List.of("http", "https").contains(uri.getScheme())) {
                throw new IllegalArgumentException("The server address must start with http:// or https://");
            }
            if (uri.getUserInfo() != null || uri.getQuery() != null) {
                throw new IllegalArgumentException("Put the key in the key field, not in the server address");
            }
        }
        String effort = clean(u.effort());
        if (effort != null && !EFFORTS.contains(effort)) throw new IllegalArgumentException("Effort must be one of " + EFFORTS);
        Stored old = stored;
        String key = u.apiKey() == null ? null : u.apiKey().strip();
        if (key == null) {
            boolean sameTarget = old != null && provider.equals(old.provider()) && Objects.equals(baseUrl, old.baseUrl());
            key = sameTarget ? old.apiKey() : null;
        } else if (key.isEmpty()) {
            key = null;
        }
        if (key != null && (key.length() > 500 || key.chars().anyMatch(ch -> ch < 0x21 || ch > 0x7e))) {
            throw new IllegalArgumentException("The key contains characters an API key cannot have");
        }
        return new Stored(provider, clean(u.model()), baseUrl, effort, key,
                range(u.maxAttempts(), 1, 5, "Attempts"), range(u.timeLimitMinutes(), 1, 60, "Minutes"),
                range(u.maxChangedLines(), 1, 300, "Changed lines"));
    }

    private PatchProofProperties.Repair effective(Stored s) {
        PatchProofProperties.Repair c = configured;
        return new PatchProofProperties.Repair(s.provider(), s.model(), s.effort() == null ? c.effort() : s.effort(),
                s.apiKey(), s.maxAttempts() == null ? c.maxAttempts() : s.maxAttempts(),
                s.timeLimitMinutes() == null ? c.timeLimit() : Duration.ofMinutes(s.timeLimitMinutes()), c.maxTurns(),
                s.maxChangedLines() == null ? c.maxChangedLines() : s.maxChangedLines(), c.maxFileBytes(), null, s.baseUrl());
    }

    private Active off(String problem) {
        return new Active(new BuildRepairer(configured, null), configured, null, problem);
    }

    private void load() {
        if (file == null || !Files.isRegularFile(file)) return;
        try {
            Stored s = json.readValue(Files.readString(file), Stored.class);
            stored = s;
            PatchProofProperties.Repair settings = effective(s);
            RepairModel model = RepairModels.create(settings, json);
            active.set(model == null ? off(null) : new Active(new BuildRepairer(settings, model), settings, "dashboard", null));
            if (model != null) log.info("AI repair uses {} (set in the dashboard)", model.describe());
        } catch (Exception e) {
            String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("Cannot use the AI repair settings in {}: {}", file, why);
            active.set(off("The saved settings cannot be used: " + why));
        }
    }

    private static String clean(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static Integer range(Integer v, int min, int max, String what) {
        if (v == null) return null;
        if (v < min || v > max) throw new IllegalArgumentException(what + " must be between " + min + " and " + max);
        return v;
    }

    /** Owner-only, written beside and moved into place, like the GitHub App's credentials. */
    private static void write(Path target, String content) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        Files.createFile(tmp);
        try {
            Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
            // non-POSIX file system: rely on the user profile's ACLs
        }
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
