-- Milestone 3: scheduled and continuous triggers. Every trigger starts ordinary scan runs (the same workflow as
-- a manual run); the scheduler fires each trigger when next_run_at is due.

CREATE TABLE run_trigger (
    id              BIGSERIAL PRIMARY KEY,
    name            TEXT        NOT NULL,
    mode            TEXT        NOT NULL CHECK (mode IN ('SCHEDULED', 'CONTINUOUS')),
    enabled         BOOLEAN     NOT NULL DEFAULT TRUE,
    repository_ids  BIGINT[],                       -- the repository group; NULL = every enabled repository
    cron            TEXT,                           -- SCHEDULED: Spring cron (sec min hour day month weekday)
    timezone        TEXT        NOT NULL DEFAULT 'UTC',
    poll_minutes    INT,                            -- CONTINUOUS: how often advisories are polled
    remediate       BOOLEAN     NOT NULL DEFAULT TRUE,
    recipients      JSONB,                          -- NULL = the configured operator recipients
    next_run_at     TIMESTAMPTZ,
    last_fired_at   TIMESTAMPTZ,
    last_run_id     BIGINT REFERENCES scan_run (id) ON DELETE SET NULL,
    last_note       TEXT,                           -- why the last firing did not start a run, if it did not
    created_by      TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK ((mode = 'SCHEDULED' AND cron IS NOT NULL) OR (mode = 'CONTINUOUS' AND poll_minutes > 0))
);
CREATE INDEX run_trigger_due ON run_trigger (next_run_at) WHERE enabled;

ALTER TABLE scan_run
    ADD COLUMN trigger_id BIGINT REFERENCES run_trigger (id) ON DELETE SET NULL,
    ADD COLUMN recipients JSONB,                    -- the trigger's recipients when the run started
    ADD COLUMN notice     TEXT;                     -- e.g. why a continuous check stayed quiet
CREATE INDEX scan_run_trigger ON scan_run (trigger_id, id DESC);
