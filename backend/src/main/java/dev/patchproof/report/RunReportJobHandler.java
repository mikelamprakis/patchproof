package dev.patchproof.report;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.jobs.JobHandler;
import dev.patchproof.jobs.JobQueue;
import dev.patchproof.scan.RunCoordinator;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * After every repository's attempt is done: writes the consolidated report and (when anything failed) the failure
 * report, queues one summary email per configured operator, and sets the run's final status. Re-running it
 * (e.g. after a retried attempt) overwrites the reports; the outbox keeps one email per run and recipient.
 */
@Component
public class RunReportJobHandler implements JobHandler {

    private static final Logger log = LoggerFactory.getLogger(RunReportJobHandler.class);

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final RunData data;
    private final JobQueue jobs;
    private final RunCoordinator coordinator;
    private final PatchProofProperties props;

    public RunReportJobHandler(JdbcClient jdbc, ObjectMapper json, RunData data, JobQueue jobs,
                               RunCoordinator coordinator, PatchProofProperties props) {
        this.jdbc = jdbc;
        this.json = json;
        this.data = data;
        this.jobs = jobs;
        this.coordinator = coordinator;
        this.props = props;
    }

    @Override
    public String type() {
        return RunCoordinator.REPORT_JOB;
    }

    @Override
    @Transactional
    public void handle(JobQueue.Job job, Runnable heartbeat) {
        long runId = json.readTree(job.payload()).get("scanRunId").asLong();
        var run = data.load(runId);
        String base = props.publicUrl() + "/scans/" + runId;
        var failures = ReportWriter.failures(run, props.publicUrl());
        String summaryUrl = base + "/reports/summary";
        String failuresUrl = failures.isPresent() ? base + "/reports/failures" : null;

        save(runId, "SUMMARY", ReportWriter.summary(run, failuresUrl));
        if (failures.isPresent()) {
            save(runId, "FAILURES", failures.get());
        } else {
            jdbc.sql("DELETE FROM run_report WHERE scan_run_id = :run AND kind = 'FAILURES'").param("run", runId).update();
        }

        if (actionable(run)) {
            var email = SummaryEmail.render(run, base, summaryUrl, failuresUrl);
            List<String> recipients = run.recipients() != null ? run.recipients() : props.notifications().recipients();
            if (recipients.isEmpty()) log.warn("Run {}: no operator recipients configured; no email queued", runId);
            for (String to : recipients) {
                var id = jdbc.sql("""
                                INSERT INTO email_outbox (scan_run_id, recipient, kind, subject, body_text, body_html, status)
                                VALUES (:run, :to, 'RUN_SUMMARY', :subject, :text, :html, 'PENDING')
                                ON CONFLICT (scan_run_id, recipient, kind) DO UPDATE
                                    SET subject = EXCLUDED.subject, body_text = EXCLUDED.body_text,
                                        body_html = EXCLUDED.body_html, status = 'PENDING'
                                    WHERE email_outbox.status <> 'SENT'
                                RETURNING id, status""")
                        .param("run", runId).param("to", to).param("subject", email.subject())
                        .param("text", email.text()).param("html", email.html())
                        .query((rs, n) -> rs.getLong(1)).optional();
                id.ifPresent(outboxId -> jobs.enqueue(EmailDeliveryJobHandler.JOB_TYPE,
                        "{\"outboxId\":" + outboxId + "}", "email:" + outboxId, 5));
            }
        } else {
            log.info("Run {} has no actionable results; staying quiet", runId);
        }
        coordinator.finalizeRun(runId);
    }

    /**
     * Manual runs email when they remediated something. Scheduled runs always email: they are the recurring report.
     * Continuous runs only get here when they found new actionable work (quiet checks finish without a report).
     */
    private static boolean actionable(RunData.Run run) {
        if (run.trigger().equals("MANUAL")) {
            return run.remediate() && run.repositories().stream().anyMatch(r -> r.attemptId() != null);
        }
        return true;
    }

    private void save(long runId, String kind, String markdown) {
        jdbc.sql("""
                        INSERT INTO run_report (scan_run_id, kind, markdown) VALUES (:run, :kind, :md)
                        ON CONFLICT (scan_run_id, kind) DO UPDATE SET markdown = EXCLUDED.markdown, created_at = now()""")
                .param("run", runId).param("kind", kind).param("md", markdown).update();
    }
}
