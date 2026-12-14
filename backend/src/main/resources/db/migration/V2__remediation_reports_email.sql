-- PatchProof milestone 2: remediation attempts, pull requests, reports, email outbox.

ALTER TABLE repository
    ADD COLUMN clone_url     TEXT,          -- defaults to https://github.com/<full_name>.git when null
    ADD COLUMN build_command TEXT;          -- defaults to the configured Maven build when null

ALTER TABLE scan_run
    ADD COLUMN remediate BOOLEAN NOT NULL DEFAULT FALSE;

-- One attempt to produce a verified candidate patch for one repository in one run.
CREATE TABLE remediation_attempt (
    id            BIGSERIAL PRIMARY KEY,
    scan_run_id   BIGINT      NOT NULL REFERENCES scan_run (id),
    repository_id BIGINT      NOT NULL REFERENCES repository (id),
    snapshot_id   BIGINT      NOT NULL REFERENCES dependency_snapshot (id),
    status        TEXT        NOT NULL,   -- PENDING, PLANNING, PATCHING, RESOLVING, BUILDING, PUBLISHING, DONE
    outcome       TEXT,                   -- PR_READY, PR_DRAFT, BLOCKED, NO_ACTION, SKIPPED, FAILED
    base_commit   TEXT        NOT NULL,
    branch        TEXT,
    patch_commit  TEXT,
    plan          JSONB       NOT NULL DEFAULT '{}',   -- changes and blockers with evidence
    verification  JSONB       NOT NULL DEFAULT '{}',   -- targeted advisories cleared, new findings introduced
    build         JSONB       NOT NULL DEFAULT '{}',   -- status, failed stage, duration, artifact digests, error excerpt
    log_path      TEXT,
    error         TEXT,
    attempts      INT         NOT NULL DEFAULT 0,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    started_at    TIMESTAMPTZ,
    completed_at  TIMESTAMPTZ,
    UNIQUE (scan_run_id, repository_id)
);
-- Only one active patch attempt per repository across all runs and triggers.
CREATE UNIQUE INDEX remediation_attempt_one_active ON remediation_attempt (repository_id)
    WHERE status <> 'DONE';

CREATE TABLE pull_request (
    id            BIGSERIAL PRIMARY KEY,
    repository_id BIGINT      NOT NULL REFERENCES repository (id),
    number        INT         NOT NULL,
    node_id       TEXT,
    url           TEXT        NOT NULL,
    head_branch   TEXT        NOT NULL,
    head_sha      TEXT,
    draft         BOOLEAN     NOT NULL,
    state         TEXT        NOT NULL,   -- open, closed
    attempt_id    BIGINT REFERENCES remediation_attempt (id),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (repository_id, number)
);

ALTER TABLE remediation_attempt ADD COLUMN pull_request_id BIGINT REFERENCES pull_request (id);

CREATE TABLE run_report (
    id          BIGSERIAL PRIMARY KEY,
    scan_run_id BIGINT      NOT NULL REFERENCES scan_run (id),
    kind        TEXT        NOT NULL,     -- SUMMARY, FAILURES
    markdown    TEXT        NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (scan_run_id, kind)
);

-- Durable outbox: one summary per run and recipient, retried by the job queue.
CREATE TABLE email_outbox (
    id          BIGSERIAL PRIMARY KEY,
    scan_run_id BIGINT      NOT NULL REFERENCES scan_run (id),
    recipient   TEXT        NOT NULL,
    kind        TEXT        NOT NULL,     -- RUN_SUMMARY
    subject     TEXT        NOT NULL,
    body_text   TEXT        NOT NULL,
    body_html   TEXT        NOT NULL,
    status      TEXT        NOT NULL,     -- PENDING, SENT, FAILED
    attempts    INT         NOT NULL DEFAULT 0,
    last_error  TEXT,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    sent_at     TIMESTAMPTZ,
    UNIQUE (scan_run_id, recipient, kind)
);
