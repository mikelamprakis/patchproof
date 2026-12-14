package dev.patchproof.report;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.jobs.JobHandler;
import dev.patchproof.jobs.JobQueue;
import jakarta.mail.internet.MimeMessage;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** Delivers one outbox entry. SENT entries are never sent again; every attempt and its error are recorded. */
@Component
public class EmailDeliveryJobHandler implements JobHandler {

    public static final String JOB_TYPE = "EMAIL_DELIVERY";

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final ObjectProvider<JavaMailSender> mail;
    private final PatchProofProperties props;

    public EmailDeliveryJobHandler(JdbcClient jdbc, ObjectMapper json, ObjectProvider<JavaMailSender> mail,
                                   PatchProofProperties props) {
        this.jdbc = jdbc;
        this.json = json;
        this.mail = mail;
        this.props = props;
    }

    @Override
    public String type() {
        return JOB_TYPE;
    }

    @Override
    public void handle(JobQueue.Job job, Runnable heartbeat) throws Exception {
        long id = json.readTree(job.payload()).get("outboxId").asLong();
        var row = jdbc.sql("SELECT recipient, subject, body_text, body_html, status FROM email_outbox WHERE id = :id")
                .param("id", id).query((rs, n) -> new String[] {rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5)}).single();
        if ("SENT".equals(row[4])) return;
        jdbc.sql("UPDATE email_outbox SET attempts = attempts + 1 WHERE id = :id").param("id", id).update();
        try {
            JavaMailSender sender = mail.getIfAvailable();
            if (sender == null) throw new IllegalStateException("mail is not configured (spring.mail.host)");
            MimeMessage message = sender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
            helper.setFrom(props.notifications().from());
            helper.setTo(row[0]);
            helper.setSubject(row[1]);
            helper.setText(row[2], row[3]);
            message.setHeader("X-PatchProof-Outbox", String.valueOf(id));
            sender.send(message);
        } catch (Exception e) {
            jdbc.sql("UPDATE email_outbox SET last_error = :e WHERE id = :id")
                    .param("e", e.getClass().getSimpleName() + ": " + e.getMessage()).param("id", id).update();
            throw e;
        }
        jdbc.sql("UPDATE email_outbox SET status = 'SENT', sent_at = now(), last_error = NULL WHERE id = :id")
                .param("id", id).update();
    }

    @Override
    public void onPermanentFailure(JobQueue.Job job, Exception cause) {
        long id = json.readTree(job.payload()).get("outboxId").asLong();
        jdbc.sql("UPDATE email_outbox SET status = 'FAILED' WHERE id = :id AND status <> 'SENT'").param("id", id).update();
    }
}
