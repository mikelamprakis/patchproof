package dev.patchproof.trigger;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Operator settings for scheduled and continuous triggers. */
@RestController
@RequestMapping("/api/triggers")
public class TriggerController {

    private final TriggerService triggers;

    public TriggerController(TriggerService triggers) {
        this.triggers = triggers;
    }

    @GetMapping
    public List<TriggerService.Trigger> list() {
        return triggers.list();
    }

    @GetMapping("/{id}")
    public TriggerService.Trigger get(@PathVariable long id) {
        return triggers.get(id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public TriggerService.Trigger create(@RequestBody TriggerService.Settings settings, Principal operator) {
        return triggers.create(settings, operator.getName());
    }

    @PutMapping("/{id}")
    public TriggerService.Trigger update(@PathVariable long id, @RequestBody TriggerService.Settings settings) {
        return triggers.update(id, settings);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable long id) {
        triggers.delete(id);
    }

    /** Starts the trigger's run now (same group, remediation and recipients). */
    @PostMapping("/{id}/run")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> run(@PathVariable long id, Principal operator) {
        return Map.of("runId", triggers.fireNow(id, operator.getName()).runId());
    }
}
