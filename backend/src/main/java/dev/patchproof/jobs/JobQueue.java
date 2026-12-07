package dev.patchproof.jobs;

import dev.patchproof.config.PatchProofProperties;
import java.time.Duration;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Durable job queue on PostgreSQL. Workers claim jobs with a lease (FOR UPDATE SKIP LOCKED); a job whose
 * lease expires (crashed worker, restart) becomes claimable again. Failed attempts retry with backoff
 * until max_attempts.
 */
@Component
public class JobQueue {

    public record Job(long id, String type, String payload, int attempts, int maxAttempts, String leaseOwner) {}

    private final JdbcClient jdbc;
    private final PatchProofProperties.Jobs props;

    public JobQueue(JdbcClient jdbc, PatchProofProperties properties) {
        this.jdbc = jdbc;
        this.props = properties.jobs();
    }

    /** Enqueues a job; returns empty when an active job with the same dedupe key already exists. */
    public Optional<Long> enqueue(String type, String payloadJson, String dedupeKey, int maxAttempts) {
        return jdbc.sql("""
                        INSERT INTO job (type, payload, status, max_attempts, dedupe_key)
                        VALUES (:type, :payload::jsonb, 'PENDING', :max, :key)
                        ON CONFLICT (dedupe_key) WHERE status IN ('PENDING', 'RUNNING') DO NOTHING
                        RETURNING id""")
                .param("type", type).param("payload", payloadJson)
                .param("max", maxAttempts).param("key", dedupeKey)
                .query(Long.class).optional();
    }

    public Optional<Job> claim(String owner) {
        return jdbc.sql("""
                        UPDATE job SET status = 'RUNNING', attempts = attempts + 1, lease_owner = :owner,
                               lease_expires_at = now() + make_interval(secs => :lease), updated_at = now()
                        WHERE id = (
                            SELECT id FROM job
                            WHERE (status = 'PENDING' AND run_after <= now())
                               OR (status = 'RUNNING' AND lease_expires_at < now())
                            ORDER BY id
                            FOR UPDATE SKIP LOCKED
                            LIMIT 1)
                        RETURNING id, type, payload::text AS payload, attempts, max_attempts, lease_owner""")
                .param("owner", owner).param("lease", (double) props.lease().toSeconds())
                .query((rs, n) -> new Job(rs.getLong("id"), rs.getString("type"), rs.getString("payload"),
                        rs.getInt("attempts"), rs.getInt("max_attempts"), rs.getString("lease_owner")))
                .optional();
    }

    /** Extends the lease while a long job makes progress. Returns false if the lease was lost. */
    public boolean heartbeat(Job job) {
        return jdbc.sql("""
                        UPDATE job SET lease_expires_at = now() + make_interval(secs => :lease), updated_at = now()
                        WHERE id = :id AND status = 'RUNNING' AND lease_owner = :owner""")
                .param("lease", (double) props.lease().toSeconds()).param("id", job.id())
                .param("owner", job.leaseOwner()).update() == 1;
    }

    public void complete(Job job) {
        jdbc.sql("""
                        UPDATE job SET status = 'DONE', lease_owner = NULL, lease_expires_at = NULL, updated_at = now()
                        WHERE id = :id AND lease_owner = :owner""")
                .param("id", job.id()).param("owner", job.leaseOwner()).update();
    }

    /** Records a failed attempt. Returns true when the job has used all its attempts. */
    public boolean fail(Job job, String error) {
        boolean permanent = job.attempts() >= job.maxAttempts();
        Duration delay = props.retryBaseDelay().multipliedBy(1L << Math.min(job.attempts() - 1, 6));
        jdbc.sql("""
                        UPDATE job SET status = :status, last_error = :error, lease_owner = NULL,
                               lease_expires_at = NULL, run_after = now() + make_interval(secs => :delay),
                               updated_at = now()
                        WHERE id = :id AND lease_owner = :owner""")
                .param("status", permanent ? "FAILED" : "PENDING")
                .param("error", truncate(error)).param("delay", (double) delay.toSeconds())
                .param("id", job.id()).param("owner", job.leaseOwner()).update();
        return permanent;
    }

    private static String truncate(String s) {
        if (s == null) return null;
        return s.length() > 4000 ? s.substring(0, 4000) : s;
    }
}
