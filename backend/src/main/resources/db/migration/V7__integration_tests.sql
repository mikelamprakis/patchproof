-- Milestone 4, part 2: cross-service integration tests.
-- A setup says which services run together, where, which handshakes to make between them, and whether a failure
-- blocks the pull request. A run is one execution: for an upgrade candidate (attempt_id) or "Test now" (NULL).

CREATE TABLE integration_setup (
    id          BIGSERIAL PRIMARY KEY,
    name        TEXT        NOT NULL,
    enabled     BOOLEAN     NOT NULL DEFAULT TRUE,
    environment TEXT        NOT NULL DEFAULT 'CONTAINERS' CHECK (environment IN ('CONTAINERS')),
    required    BOOLEAN     NOT NULL DEFAULT TRUE,     -- a failure keeps the PR a draft and fails its commit status
    version     INT         NOT NULL DEFAULT 1,        -- incremented by every change; recorded with each run
    config      JSONB       NOT NULL,                  -- services, dependencies, handshakes, suite, limits
    created_by  TEXT,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE integration_run (
    id           BIGSERIAL PRIMARY KEY,
    setup_id     BIGINT      REFERENCES integration_setup (id) ON DELETE SET NULL,
    attempt_id   BIGINT      REFERENCES remediation_attempt (id),
    status       TEXT        NOT NULL,                 -- QUEUED, RUNNING, PASSED, FAILED, BLOCKED, NOT_RUN
    result       JSONB,                                -- tested artifacts, handshakes, test command, notes
    log_path     TEXT,
    requested_by TEXT,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    started_at   TIMESTAMPTZ,
    completed_at TIMESTAMPTZ
);
CREATE INDEX integration_run_setup ON integration_run (setup_id, id DESC);
CREATE INDEX integration_run_attempt ON integration_run (attempt_id);
