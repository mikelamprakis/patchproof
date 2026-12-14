package dev.patchproof.trigger;

import dev.patchproof.config.PatchProofProperties;
import dev.patchproof.scan.ScanService;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Scheduled and continuous triggers. Both start ordinary scan runs (the manual workflow), for their repository
 * group, with their remediation and recipient settings.
 *
 * <ul>
 *   <li>SCHEDULED fires on a cron expression in the trigger's timezone: a recurring full run.</li>
 *   <li>CONTINUOUS polls advisories every few minutes, and checks sooner when a repository in its group gets a
 *       new default-branch inventory. Its runs stay quiet unless they find new actionable work.</li>
 * </ul>
 *
 * A trigger never overlaps itself: while its previous run is still going, a due firing is skipped. A trigger
 * that was due while PatchProof was down fires once when it is back, not once per missed slot.
 */
@Service
public class TriggerService {

    private static final Logger log = LoggerFactory.getLogger(TriggerService.class);
    private static final Pattern EMAIL = Pattern.compile("[^@\\s]+@[^@\\s]+\\.[^@\\s]+");
    private static final TypeReference<List<String>> STRINGS = new TypeReference<>() {};

    public record Trigger(long id, String name, String mode, boolean enabled, List<Long> repositoryIds, String cron,
                          String timezone, Integer pollMinutes, boolean remediate, List<String> recipients,
                          Instant nextRunAt, Instant lastFiredAt, Long lastRunId, String lastNote) {}

    /** What an operator can set. repositoryIds and recipients: null or empty means "all" and "the defaults". */
    public record Settings(String name, String mode, Boolean enabled, List<Long> repositoryIds, String cron,
                           String timezone, Integer pollMinutes, Boolean remediate, List<String> recipients) {}

    public record Fired(Long runId, String note) {}

    private final JdbcClient jdbc;
    private final ScanService scans;
    private final ObjectMapper json;
    private final PatchProofProperties.Triggers props;
    private final Clock clock;

    @Autowired
    public TriggerService(JdbcClient jdbc, ScanService scans, ObjectMapper json, PatchProofProperties properties) {
        this(jdbc, scans, json, properties, Clock.systemUTC());
    }

    TriggerService(JdbcClient jdbc, ScanService scans, ObjectMapper json, PatchProofProperties properties, Clock clock) {
        this.jdbc = jdbc;
        this.scans = scans;
        this.json = json;
        this.props = properties.triggers();
        this.clock = clock;
    }

    // --- settings ------------------------------------------------------------------------------------------------

    public List<Trigger> list() {
        return jdbc.sql(SELECT + " ORDER BY id").query(this::map).list();
    }

    public Trigger get(long id) {
        return jdbc.sql(SELECT + " WHERE id = :id").param("id", id).query(this::map).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no trigger " + id));
    }

    @Transactional
    public Trigger create(Settings s, String by) {
        Settings v = validate(s);
        long id = jdbc.sql("""
                        INSERT INTO run_trigger (name, mode, enabled, repository_ids, cron, timezone, poll_minutes,
                                                 remediate, recipients, next_run_at, created_by)
                        VALUES (:name, :mode, :enabled, CAST(:repos AS bigint[]), :cron, :tz, :poll, :remediate, :recipients::jsonb,
                                :next, :by)
                        RETURNING id""")
                .param("name", v.name()).param("mode", v.mode()).param("enabled", v.enabled())
                .param("repos", array(v.repositoryIds())).param("cron", v.cron()).param("tz", v.timezone())
                .param("poll", v.pollMinutes()).param("remediate", v.remediate())
                .param("recipients", recipientsJson(v.recipients()))
                .param("next", v.enabled() ? java.sql.Timestamp.from(next(v, now())) : null).param("by", by)
                .query(Long.class).single();
        return get(id);
    }

    @Transactional
    public Trigger update(long id, Settings s) {
        get(id);
        Settings v = validate(s);
        jdbc.sql("""
                        UPDATE run_trigger SET name = :name, mode = :mode, enabled = :enabled, repository_ids = CAST(:repos AS bigint[]),
                               cron = :cron, timezone = :tz, poll_minutes = :poll, remediate = :remediate,
                               recipients = :recipients::jsonb, next_run_at = :next, last_note = NULL,
                               updated_at = now()
                        WHERE id = :id""")
                .param("name", v.name()).param("mode", v.mode()).param("enabled", v.enabled())
                .param("repos", array(v.repositoryIds())).param("cron", v.cron()).param("tz", v.timezone())
                .param("poll", v.pollMinutes()).param("remediate", v.remediate())
                .param("recipients", recipientsJson(v.recipients()))
                .param("next", v.enabled() ? java.sql.Timestamp.from(next(v, now())) : null).param("id", id)
                .update();
        return get(id);
    }

    @Transactional
    public void delete(long id) {
        if (jdbc.sql("DELETE FROM run_trigger WHERE id = :id").param("id", id).update() == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no trigger " + id);
        }
    }

    // --- firing --------------------------------------------------------------------------------------------------

    /** Fires one due trigger, if any. Returns whether there was one (the scheduler calls again until not). */
    @Transactional
    public boolean fireDue() {
        Optional<Trigger> due = jdbc.sql(SELECT + " " + """
                         WHERE enabled AND next_run_at <= :now ORDER BY next_run_at, id
                         LIMIT 1 FOR UPDATE SKIP LOCKED""")
                .param("now", java.sql.Timestamp.from(now())).query(this::map).optional();
        if (due.isEmpty()) return false;
        Trigger t = due.get();
        Fired fired = fire(t, "trigger: " + t.name());
        log.info("Trigger {} ({}) fired: {}", t.id(), t.mode(), fired.runId() != null ? "run #" + fired.runId() : fired.note());
        return true;
    }

    /** "Run now" on a trigger: starts its run at once. A continuous trigger's polling restarts from now. */
    @Transactional
    public Fired fireNow(long id, String operator) {
        Trigger t = jdbc.sql(SELECT + " WHERE id = :id FOR UPDATE").param("id", id).query(this::map).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no trigger " + id));
        Fired fired = fire(t, operator);
        if (fired.runId() == null) throw new ResponseStatusException(HttpStatus.CONFLICT, fired.note());
        return fired;
    }

    private Fired fire(Trigger t, String requestedBy) {
        Instant now = now();
        Instant next = !t.enabled() ? null
                : t.mode().equals("SCHEDULED") && t.nextRunAt() != null && t.nextRunAt().isAfter(now) ? t.nextRunAt()
                : next(t, now);

        String note = null;
        Long runId = null;
        Optional<String> active = t.lastRunId() == null ? Optional.empty() : jdbc.sql("""
                        SELECT status FROM scan_run WHERE id = :id AND status IN ('QUEUED', 'RUNNING')""")
                .param("id", t.lastRunId()).query(String.class).optional();
        List<Long> group = t.repositoryIds();
        int repos = jdbc.sql("""
                        SELECT count(*) FROM repository WHERE enabled AND (:all OR id = ANY(CAST(:ids AS bigint[])))""")
                .param("all", group == null).param("ids", array(group)).query(Integer.class).single();
        if (active.isPresent()) {
            note = "skipped: its previous run #" + t.lastRunId() + " is still in progress";
        } else if (repos == 0) {
            note = "skipped: no enabled repositories in its group";
        } else {
            runId = scans.request(t.mode(), t.id(), group, requestedBy, t.remediate(), t.recipients());
        }
        jdbc.sql("""
                        UPDATE run_trigger SET next_run_at = :next, last_fired_at = :now,
                               last_run_id = COALESCE(:run, last_run_id), last_note = :note
                        WHERE id = :id""")
                .param("next", next == null ? null : java.sql.Timestamp.from(next))
                .param("now", java.sql.Timestamp.from(now)).param("run", runId).param("note", note)
                .param("id", t.id()).update();
        return new Fired(runId, note);
    }

    /**
     * A repository got a new default-branch inventory: continuous triggers covering it check within change-delay,
     * instead of waiting for their next poll.
     */
    @Transactional
    public int repositoryChanged(long repositoryId) {
        return jdbc.sql("""
                        UPDATE run_trigger SET next_run_at = LEAST(COALESCE(next_run_at, :soon), :soon)
                        WHERE enabled AND mode = 'CONTINUOUS'
                          AND (repository_ids IS NULL OR :repo = ANY(repository_ids))""")
                .param("soon", java.sql.Timestamp.from(now().plus(props.changeDelay())))
                .param("repo", repositoryId).update();
    }

    // --- schedule maths ------------------------------------------------------------------------------------------

    static Instant next(String mode, String cron, String timezone, Integer pollMinutes, Instant after) {
        if (mode.equals("CONTINUOUS")) return after.plusSeconds(60L * pollMinutes);
        ZonedDateTime next = CronExpression.parse(cron).next(after.atZone(ZoneId.of(timezone)));
        if (next == null) throw new IllegalArgumentException("the schedule never fires");
        return next.toInstant();
    }

    private static Instant next(Trigger t, Instant after) {
        return next(t.mode(), t.cron(), t.timezone(), t.pollMinutes(), after);
    }

    private static Instant next(Settings s, Instant after) {
        return next(s.mode(), s.cron(), s.timezone(), s.pollMinutes(), after);
    }

    private Settings validate(Settings s) {
        if (s == null) throw bad("settings are required");
        String name = s.name() == null ? "" : s.name().trim();
        if (name.isEmpty() || name.length() > 80) throw bad("name must be 1 to 80 characters");
        String mode = s.mode() == null ? "" : s.mode().trim().toUpperCase();
        if (!mode.equals("SCHEDULED") && !mode.equals("CONTINUOUS")) throw bad("mode must be SCHEDULED or CONTINUOUS");

        String timezone = s.timezone() == null || s.timezone().isBlank() ? "UTC" : s.timezone().trim();
        try {
            ZoneId.of(timezone);
        } catch (DateTimeException e) {
            throw bad("unknown timezone " + timezone);
        }
        String cron = null;
        Integer poll = null;
        if (mode.equals("SCHEDULED")) {
            cron = s.cron() == null ? "" : s.cron().trim().replaceAll("\\s+", " ");
            try {
                CronExpression.parse(cron);
            } catch (IllegalArgumentException e) {
                throw bad("invalid schedule \"" + cron + "\": use six fields, seconds first (e.g. 0 0 6 * * MON-FRI)");
            }
            try {
                next(mode, cron, timezone, null, now());
            } catch (IllegalArgumentException e) {
                throw bad(e.getMessage());
            }
        } else {
            poll = s.pollMinutes();
            if (poll == null || poll < props.minPollMinutes() || poll > 7 * 24 * 60) {
                throw bad("polling interval must be between " + props.minPollMinutes() + " and 10080 minutes");
            }
        }

        List<Long> repos = s.repositoryIds() == null || s.repositoryIds().isEmpty() ? null
                : s.repositoryIds().stream().distinct().sorted().toList();
        if (repos != null) {
            int known = jdbc.sql("SELECT count(*) FROM repository WHERE id = ANY(CAST(:ids AS bigint[]))").param("ids", array(repos))
                    .query(Integer.class).single();
            if (known != repos.size()) throw bad("unknown repository in the group");
        }
        List<String> recipients = null;
        if (s.recipients() != null && !s.recipients().isEmpty()) {
            recipients = new ArrayList<>();
            for (String r : s.recipients()) {
                String address = r == null ? "" : r.trim();
                if (address.isEmpty()) continue;
                if (!EMAIL.matcher(address).matches() || address.length() > 254) throw bad("invalid email address " + address);
                if (!recipients.contains(address)) recipients.add(address);
            }
            if (recipients.isEmpty()) recipients = null;
        }
        return new Settings(name, mode, s.enabled() == null || s.enabled(), repos, cron, timezone, poll,
                s.remediate() == null || s.remediate(), recipients);
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private Instant now() {
        return clock.instant();
    }

    // --- rows ----------------------------------------------------------------------------------------------------

    private static final String SELECT = """
            SELECT id, name, mode, enabled, repository_ids, cron, timezone, poll_minutes, remediate,
                   recipients::text AS recipients, next_run_at, last_fired_at, last_run_id, last_note
            FROM run_trigger""";

    private Trigger map(ResultSet rs, int n) throws SQLException {
        Array repos = rs.getArray("repository_ids");
        String recipients = rs.getString("recipients");
        return new Trigger(rs.getLong("id"), rs.getString("name"), rs.getString("mode"), rs.getBoolean("enabled"),
                repos == null ? null : Arrays.stream((Long[]) repos.getArray()).toList(), rs.getString("cron"),
                rs.getString("timezone"), (Integer) rs.getObject("poll_minutes"), rs.getBoolean("remediate"),
                recipients == null ? null : json.readValue(recipients, STRINGS),
                instant(rs, "next_run_at"), instant(rs, "last_fired_at"), (Long) rs.getObject("last_run_id"),
                rs.getString("last_note"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var ts = rs.getTimestamp(column);
        return ts == null ? null : ts.toInstant();
    }

    private static Long[] array(List<Long> ids) {
        return ids == null ? null : ids.toArray(Long[]::new);
    }

    private String recipientsJson(List<String> recipients) {
        return recipients == null ? null : json.writeValueAsString(recipients);
    }
}
