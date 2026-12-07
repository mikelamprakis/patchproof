package dev.patchproof.demo;

import java.io.IOException;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Operator controls for the local demo: switch recorded advisory scenarios and simulate an OSV outage. */
@RestController
@RequestMapping("/api/demo/osv")
@ConditionalOnProperty(name = "patchproof.demo.mock-osv.enabled", havingValue = "true")
public class DemoController {

    public record ScenarioRequest(String scenario) {}

    public record OutageRequest(boolean enabled) {}

    private final MockOsvServer mock;

    public DemoController(MockOsvServer mock) {
        this.mock = mock;
    }

    @GetMapping
    public Map<String, Object> state() throws IOException {
        return Map.of("scenario", mock.scenario(), "scenarios", mock.scenarios(), "outage", mock.outage());
    }

    @PostMapping("/scenario")
    public Map<String, Object> scenario(@RequestBody ScenarioRequest request) throws IOException {
        mock.useScenario(request.scenario());
        return state();
    }

    @PostMapping("/outage")
    public Map<String, Object> outage(@RequestBody OutageRequest request) throws IOException {
        mock.setOutage(request.enabled());
        return state();
    }
}
