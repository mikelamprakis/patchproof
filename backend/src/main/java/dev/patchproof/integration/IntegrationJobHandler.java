package dev.patchproof.integration;

import dev.patchproof.jobs.JobHandler;
import dev.patchproof.jobs.JobQueue;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** Runs "Test now" requests. Tests of upgrades run inside the remediation job instead. */
@Component
public class IntegrationJobHandler implements JobHandler {

    private final IntegrationService service;
    private final ObjectMapper json;

    public IntegrationJobHandler(IntegrationService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    @Override
    public String type() {
        return IntegrationService.JOB_TYPE;
    }

    @Override
    public void handle(JobQueue.Job job, Runnable heartbeat) {
        service.execute(runId(job), heartbeat);
    }

    @Override
    public void onPermanentFailure(JobQueue.Job job, Exception cause) {
        service.stop(runId(job), "The test stopped unexpectedly: " + cause.getMessage());
    }

    private long runId(JobQueue.Job job) {
        return json.readTree(job.payload()).get("integrationRunId").asLong();
    }
}
