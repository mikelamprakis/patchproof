package dev.patchproof.jobs;

/** Executes one job type. Handlers must be idempotent: a job can run again after a crash or lost lease. */
public interface JobHandler {

    String type();

    void handle(JobQueue.Job job, Runnable heartbeat) throws Exception;

    /** Called once when the job has exhausted its attempts. */
    default void onPermanentFailure(JobQueue.Job job, Exception cause) {}
}
