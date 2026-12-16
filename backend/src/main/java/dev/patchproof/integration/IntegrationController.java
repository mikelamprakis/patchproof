package dev.patchproof.integration;

import dev.patchproof.web.LogFiles;
import java.io.IOException;
import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Operator settings and results of cross-service integration tests. */
@RestController
@RequestMapping("/api/integration")
public class IntegrationController {

    public record Enabled(boolean enabled) {}

    private final IntegrationService service;
    private final IntegrationTester tester;
    private final LogFiles logs;

    public IntegrationController(IntegrationService service, IntegrationTester tester, LogFiles logs) {
        this.service = service;
        this.tester = tester;
        this.logs = logs;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        String reason = tester.unavailable();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", reason == null);
        out.put("reason", reason);
        return out;
    }

    @GetMapping("/setups")
    public List<Map<String, Object>> setups() {
        return service.setups();
    }

    @PostMapping("/setups")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@RequestBody IntegrationService.Settings settings, Principal operator) {
        return service.create(settings, operator.getName());
    }

    @PutMapping("/setups/{id}")
    public Map<String, Object> update(@PathVariable long id, @RequestBody IntegrationService.Settings settings) {
        return service.update(id, settings);
    }

    @PutMapping("/setups/{id}/enabled")
    public Map<String, Object> enable(@PathVariable long id, @RequestBody Enabled enabled) {
        return service.setEnabled(id, enabled.enabled());
    }

    @DeleteMapping("/setups/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable long id) {
        service.delete(id);
    }

    @GetMapping("/setups/{id}/runs")
    public List<Map<String, Object>> runs(@PathVariable long id) {
        return service.runs(id);
    }

    /** Tests the current versions together, without an upgrade. */
    @PostMapping("/setups/{id}/run")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> run(@PathVariable long id, Principal operator) {
        return Map.of("runId", service.testNow(id, operator.getName()));
    }

    @GetMapping(value = "/runs/{id}/log", produces = "text/plain;charset=UTF-8")
    public ResponseEntity<String> log(@PathVariable long id) throws IOException {
        return logs.tail(service.logPath(id));
    }
}
