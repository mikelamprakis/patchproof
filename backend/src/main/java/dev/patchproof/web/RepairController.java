package dev.patchproof.web;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.repair.BuildRepairer;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Whether the AI repair of broken builds is available, and its limits, for the dashboard. */
@RestController
public class RepairController {

    private final BuildRepairer repairer;
    private final PatchProofProperties.Repair settings;

    public RepairController(BuildRepairer repairer, PatchProofProperties props) {
        this.repairer = repairer;
        this.settings = props.repair();
    }

    @GetMapping("/api/repair")
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", repairer.available());
        out.put("provider", repairer.provider());
        out.put("maxAttempts", settings.maxAttempts());
        out.put("timeLimitMinutes", settings.timeLimit().toMinutes());
        out.put("maxChangedLines", settings.maxChangedLines());
        return out;
    }
}
