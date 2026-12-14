package dev.patchproof.trigger;

import dev.patchproof.config.PatchProofProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Fires due triggers. State lives in the database (next_run_at, claimed with SKIP LOCKED), so several PatchProof
 * instances, restarts and missed ticks are all safe: a due trigger fires exactly once.
 */
@Component
public class TriggerScheduler {

    private static final Logger log = LoggerFactory.getLogger(TriggerScheduler.class);
    private static final int MAX_PER_TICK = 50;

    private final TriggerService triggers;
    private final boolean enabled;

    public TriggerScheduler(TriggerService triggers, PatchProofProperties props) {
        this.triggers = triggers;
        this.enabled = props.triggers().enabled();
    }

    @Scheduled(fixedDelayString = "${patchproof.triggers.tick:30s}", initialDelayString = "${patchproof.triggers.tick:30s}")
    public void tick() {
        if (!enabled) return;
        try {
            for (int i = 0; i < MAX_PER_TICK && triggers.fireDue(); i++) {
                // keep firing until nothing is due
            }
        } catch (RuntimeException e) {
            log.error("Firing triggers failed; retrying on the next tick", e);
        }
    }
}
