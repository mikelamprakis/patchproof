package dev.patchproof.jobs;

import dev.patchproof.config.PatchProofProperties;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Polls the job table and runs claimed jobs. Drains everything claimable on each tick. */
@Component
public class JobWorker {

    private static final Logger log = LoggerFactory.getLogger(JobWorker.class);

    private final JobQueue queue;
    private final Map<String, JobHandler> handlers;
    private final boolean enabled;
    private final Duration lease;
    private final String owner = ManagementFactory.getRuntimeMXBean().getName() + "/" + UUID.randomUUID();

    public JobWorker(JobQueue queue, List<JobHandler> handlers, PatchProofProperties properties) {
        this.queue = queue;
        this.handlers = handlers.stream().collect(Collectors.toMap(JobHandler::type, Function.identity()));
        this.enabled = properties.jobs().workerEnabled();
        this.lease = properties.jobs().lease();
    }

    @Scheduled(fixedDelayString = "${patchproof.jobs.poll-interval:1s}")
    public void poll() {
        if (enabled) {
            drain();
        }
    }

    /** Runs jobs until none are claimable. Public so tests and admin actions can drive it synchronously. */
    public int drain() {
        int ran = 0;
        while (true) {
            var claimed = queue.claim(owner);
            if (claimed.isEmpty()) return ran;
            run(claimed.get());
            ran++;
        }
    }

    private void run(JobQueue.Job job) {
        JobHandler handler = handlers.get(job.type());
        if (handler == null) {
            queue.fail(job, "No handler for job type " + job.type());
            return;
        }
        // A build can take longer than a lease. Renewing in the background keeps leases short, so that the work of
        // a stopped server is picked up soon after it starts again.
        Thread renewal = Thread.ofVirtual().name("lease-" + job.id()).start(() -> renew(job));
        try {
            handler.handle(job, () -> queue.heartbeat(job));
            queue.complete(job);
        } catch (Exception e) {
            log.warn("Job {} ({}) attempt {}/{} failed: {}", job.id(), job.type(), job.attempts(),
                    job.maxAttempts(), e.toString());
            if (queue.fail(job, e.toString())) {
                handler.onPermanentFailure(job, e);
            }
        } finally {
            renewal.interrupt();
        }
    }

    private void renew(JobQueue.Job job) {
        try {
            while (true) {
                Thread.sleep(lease.dividedBy(4));
                try {
                    if (!queue.heartbeat(job)) return;
                } catch (RuntimeException e) {
                    log.warn("Could not renew the lease of job {}: {}", job.id(), e.toString());
                }
            }
        } catch (InterruptedException e) {
            // the job is over
        }
    }
}
