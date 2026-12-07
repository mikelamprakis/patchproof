-- PatchProof milestone 1: inventory, advisories, findings, scan runs, durable jobs.

-- GitHub App installations (populated by the GitHub integration; optional in local demo).
CREATE TABLE github_installation (
    id                     BIGSERIAL PRIMARY KEY,
    github_installation_id BIGINT      NOT NULL UNIQUE,
    account_login          TEXT        NOT NULL,
    created_at             TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE repository (
    id                  BIGSERIAL PRIMARY KEY,
    installation_id     BIGINT REFERENCES github_installation (id),
    full_name           TEXT        NOT NULL UNIQUE,          -- owner/name
    default_branch      TEXT        NOT NULL DEFAULT 'main',
    ingest_token_hash   TEXT        NOT NULL,                 -- sha-256 of the CI upload token
    enabled             BOOLEAN     NOT NULL DEFAULT TRUE,
    current_snapshot_id BIGINT,                               -- latest imported default-branch snapshot
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- One resolved dependency inventory of a repository at an exact commit.
CREATE TABLE dependency_snapshot (
    id            BIGSERIAL PRIMARY KEY,
    repository_id BIGINT      NOT NULL REFERENCES repository (id),
    ecosystem     TEXT        NOT NULL,                       -- Maven, npm, PyPI
    commit_sha    TEXT        NOT NULL,
    ref           TEXT        NOT NULL,
    source        TEXT        NOT NULL,                       -- CI_UPLOAD
    content_hash  TEXT        NOT NULL,                       -- sha-256 of the normalised tree
    module_count  INT         NOT NULL,
    package_count INT         NOT NULL,
    imported_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (repository_id, commit_sha, content_hash)
);

ALTER TABLE repository
    ADD CONSTRAINT repository_current_snapshot_fk
        FOREIGN KEY (current_snapshot_id) REFERENCES dependency_snapshot (id);

CREATE TABLE snapshot_module (
    id          BIGSERIAL PRIMARY KEY,
    snapshot_id BIGINT NOT NULL REFERENCES dependency_snapshot (id) ON DELETE CASCADE,
    coordinates TEXT   NOT NULL,                              -- groupId:artifactId:version
    UNIQUE (snapshot_id, coordinates)
);

-- Every occurrence of a package in the tree: one row per (module, path).
CREATE TABLE snapshot_package (
    id           BIGSERIAL PRIMARY KEY,
    snapshot_id  BIGINT  NOT NULL REFERENCES dependency_snapshot (id) ON DELETE CASCADE,
    module_id    BIGINT  NOT NULL REFERENCES snapshot_module (id) ON DELETE CASCADE,
    ecosystem    TEXT    NOT NULL,
    name         TEXT    NOT NULL,                            -- Maven: groupId:artifactId
    version      TEXT    NOT NULL,
    scope        TEXT    NOT NULL,
    type         TEXT    NOT NULL,
    classifier   TEXT    NOT NULL DEFAULT '',
    optional     BOOLEAN NOT NULL DEFAULT FALSE,
    direct       BOOLEAN NOT NULL,
    depth        INT     NOT NULL,
    path         JSONB   NOT NULL                             -- ["module g:a:v", ..., "this g:a:v"]
);
CREATE INDEX snapshot_package_lookup ON snapshot_package (snapshot_id, ecosystem, name, version);

-- Advisory records as published by OSV (id is the OSV id, e.g. GHSA-...).
CREATE TABLE advisory (
    id           TEXT PRIMARY KEY,
    canonical_id TEXT        NOT NULL,                        -- shared by advisories that alias each other
    summary      TEXT,
    details      TEXT,
    published    TIMESTAMPTZ,
    modified     TIMESTAMPTZ NOT NULL,
    withdrawn    TIMESTAMPTZ,
    severity     JSONB       NOT NULL DEFAULT '[]',
    refs         JSONB       NOT NULL DEFAULT '[]',
    raw          JSONB       NOT NULL,
    fetched_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX advisory_canonical ON advisory (canonical_id);

CREATE TABLE advisory_alias (
    advisory_id TEXT NOT NULL REFERENCES advisory (id) ON DELETE CASCADE,
    alias       TEXT NOT NULL,
    PRIMARY KEY (advisory_id, alias)
);
CREATE INDEX advisory_alias_alias ON advisory_alias (alias);

CREATE TABLE advisory_affected (
    id           BIGSERIAL PRIMARY KEY,
    advisory_id  TEXT  NOT NULL REFERENCES advisory (id) ON DELETE CASCADE,
    ecosystem    TEXT  NOT NULL,
    package_name TEXT  NOT NULL,
    ranges       JSONB NOT NULL DEFAULT '[]',
    versions     JSONB NOT NULL DEFAULT '[]'
);
CREATE INDEX advisory_affected_pkg ON advisory_affected (ecosystem, package_name);

-- Last OSV answer per exact package version: shared by every repository (deduplicated lookups).
CREATE TABLE osv_lookup (
    ecosystem   TEXT        NOT NULL,
    name        TEXT        NOT NULL,
    version     TEXT        NOT NULL,
    vulns       JSONB       NOT NULL,                         -- [{"id":..,"modified":..}]
    queried_at  TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (ecosystem, name, version)
);

CREATE TABLE scan_run (
    id              BIGSERIAL PRIMARY KEY,
    trigger         TEXT        NOT NULL,                     -- MANUAL, SCHEDULED, CONTINUOUS
    status          TEXT        NOT NULL,                     -- QUEUED, RUNNING, COMPLETED, INCOMPLETE, FAILED
    stage           TEXT        NOT NULL DEFAULT 'QUEUED',    -- QUEUED, LOOKUP, ADVISORIES, RECONCILE, DONE
    requested_by    TEXT,
    requested_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    started_at      TIMESTAMPTZ,
    completed_at    TIMESTAMPTZ,
    packages_total  INT,
    packages_failed INT,
    error           TEXT
);

CREATE TABLE scan_repo (
    scan_run_id       BIGINT NOT NULL REFERENCES scan_run (id),
    repository_id     BIGINT NOT NULL REFERENCES repository (id),
    snapshot_id       BIGINT REFERENCES dependency_snapshot (id),
    status            TEXT   NOT NULL,                        -- PENDING, COMPLETED, INCOMPLETE, SKIPPED, FAILED
    findings_open     INT,
    findings_new      INT,
    findings_resolved INT,
    note              TEXT,
    completed_at      TIMESTAMPTZ,
    PRIMARY KEY (scan_run_id, repository_id)
);

-- A vulnerable package version in a repository. Deduplicated by repo + canonical advisory + package + version.
CREATE TABLE finding (
    id                     BIGSERIAL PRIMARY KEY,
    repository_id          BIGINT      NOT NULL REFERENCES repository (id),
    canonical_advisory_id  TEXT        NOT NULL,
    ecosystem              TEXT        NOT NULL,
    package_name           TEXT        NOT NULL,
    version                TEXT        NOT NULL,
    status                 TEXT        NOT NULL,              -- OPEN, RESOLVED
    origin                 TEXT        NOT NULL,              -- ONBOARDING, NEW_ADVISORY, INTRODUCED_BY_CHANGE
    fixed_versions         JSONB       NOT NULL DEFAULT '[]', -- fixes applicable to this version
    first_seen_at          TIMESTAMPTZ NOT NULL,
    first_seen_scan_id     BIGINT      NOT NULL REFERENCES scan_run (id),
    first_seen_snapshot_id BIGINT      NOT NULL REFERENCES dependency_snapshot (id),
    last_seen_at           TIMESTAMPTZ NOT NULL,
    last_seen_snapshot_id  BIGINT      NOT NULL REFERENCES dependency_snapshot (id),
    resolved_at            TIMESTAMPTZ,
    UNIQUE (repository_id, canonical_advisory_id, ecosystem, package_name, version)
);

-- Where the vulnerable package appears in a given snapshot (dependency paths).
CREATE TABLE finding_occurrence (
    finding_id  BIGINT  NOT NULL REFERENCES finding (id) ON DELETE CASCADE,
    snapshot_id BIGINT  NOT NULL REFERENCES dependency_snapshot (id) ON DELETE CASCADE,
    module      TEXT    NOT NULL,
    scope       TEXT    NOT NULL,
    direct      BOOLEAN NOT NULL,
    path        JSONB   NOT NULL,
    PRIMARY KEY (finding_id, snapshot_id, module, path)
);

CREATE TABLE finding_event (
    id          BIGSERIAL PRIMARY KEY,
    finding_id  BIGINT      NOT NULL REFERENCES finding (id) ON DELETE CASCADE,
    scan_run_id BIGINT      REFERENCES scan_run (id),
    type        TEXT        NOT NULL,                         -- OPENED, FIX_ANNOUNCED, ADVISORY_UPDATED, RESOLVED, REOPENED
    detail      JSONB       NOT NULL DEFAULT '{}',
    at          TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX finding_event_finding ON finding_event (finding_id);

-- Durable, lease-based background jobs.
CREATE TABLE job (
    id               BIGSERIAL PRIMARY KEY,
    type             TEXT        NOT NULL,
    payload          JSONB       NOT NULL,
    status           TEXT        NOT NULL,                    -- PENDING, RUNNING, DONE, FAILED
    attempts         INT         NOT NULL DEFAULT 0,
    max_attempts     INT         NOT NULL DEFAULT 5,
    run_after        TIMESTAMPTZ NOT NULL DEFAULT now(),
    lease_owner      TEXT,
    lease_expires_at TIMESTAMPTZ,
    last_error       TEXT,
    dedupe_key       TEXT,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX job_claimable ON job (status, run_after);
-- At most one active job per dedupe key (e.g. one scan at a time).
CREATE UNIQUE INDEX job_active_dedupe ON job (dedupe_key) WHERE status IN ('PENDING', 'RUNNING');
