package dev.patchproof.web;

import dev.patchproof.repair.RepairModel;
import dev.patchproof.repair.RepairSettings;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** The AI repair of broken builds: whether it is on, its settings, and a connection test. */
@RestController
public class RepairController {

    private final RepairSettings settings;

    public RepairController(RepairSettings settings) {
        this.settings = settings;
    }

    @GetMapping("/api/repair")
    public Map<String, Object> status() {
        var active = settings.active();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", active.repairer().available());
        out.put("provider", active.repairer().provider());
        out.put("maxAttempts", active.settings().maxAttempts());
        out.put("timeLimitMinutes", active.settings().timeLimit().toMinutes());
        out.put("maxChangedLines", active.settings().maxChangedLines());
        return out;
    }

    /** The settings for the dashboard. The key itself is never returned. */
    @GetMapping("/api/repair/settings")
    public Map<String, Object> settings() {
        var active = settings.active();
        Map<String, Object> out = new LinkedHashMap<>(status());
        out.put("source", active.source());
        out.put("editable", settings.storable());
        out.put("problem", active.problem());
        var s = settings.storedWithoutKey();
        var e = active.settings();
        boolean config = settings.fromConfig();
        out.put("settings", Map.of(
                "provider", config ? e.provider() : s == null ? "none" : s.provider(),
                "model", nz(config ? e.model() : s == null ? null : s.model()),
                "baseUrl", nz(config ? e.baseUrl() : s == null ? null : s.baseUrl()),
                "effort", nz(config ? e.effort() : s == null ? null : s.effort()),
                "maxAttempts", e.maxAttempts(),
                "timeLimitMinutes", e.timeLimit().toMinutes(),
                "maxChangedLines", e.maxChangedLines()));
        out.put("keySaved", config ? e.apiKey() != null && !e.apiKey().isBlank() : settings.keySaved());
        out.put("efforts", List.of("low", "medium", "high", "xhigh", "max"));
        return out;
    }

    @PutMapping("/api/repair/settings")
    public Map<String, Object> save(@RequestBody RepairSettings.Update update) {
        try {
            settings.save(update);
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
        return settings();
    }

    /**
     * Sends one short request with the given (unsaved) settings, so a wrong key or server shows up before a real
     * repair needs it. With Claude or OpenAI this is a small paid request.
     */
    @PostMapping("/api/repair/test")
    public Map<String, Object> test(@RequestBody RepairSettings.Update update) {
        RepairModel model = settings.probe(update);
        if (model == null) throw new IllegalArgumentException("Choose a provider first");
        Instant started = Instant.now();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", model.describe());
        try {
            var turn = model.start(new RepairModel.Request("You check that an API connection works.",
                    "Reply with the single word OK.", List.of(), 0)).next(List.of());
            String reply = turn.text() == null ? "" : turn.text().strip();
            out.put("ok", true);
            out.put("reply", reply.length() > 200 ? reply.substring(0, 200) + "…" : reply);
        } catch (RuntimeException ex) {
            String why = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            int nl = why.indexOf('\n');
            out.put("ok", false);
            out.put("error", (nl < 0 ? why : why.substring(0, nl)).substring(0, Math.min(300, nl < 0 ? why.length() : nl)));
        }
        out.put("millis", Duration.between(started, Instant.now()).toMillis());
        return out;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
