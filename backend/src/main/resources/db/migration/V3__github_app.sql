-- GitHub App integration: installations, repositories synced from them, automatic inventory, webhook deliveries.

ALTER TABLE github_installation
    ADD COLUMN account_id           BIGINT,
    ADD COLUMN account_type         TEXT,                          -- User | Organization
    ADD COLUMN repository_selection TEXT,                          -- all | selected
    ADD COLUMN suspended_at         TIMESTAMPTZ,
    ADD COLUMN deleted_at           TIMESTAMPTZ,                   -- uninstalled; kept for history
    ADD COLUMN synced_at            TIMESTAMPTZ,
    ADD COLUMN updated_at           TIMESTAMPTZ NOT NULL DEFAULT now();

ALTER TABLE repository
    ADD COLUMN github_repo_id       BIGINT UNIQUE,                 -- stable across renames and transfers
    ADD COLUMN source               TEXT        NOT NULL DEFAULT 'MANUAL',   -- MANUAL | GITHUB_APP
    ADD COLUMN private              BOOLEAN,
    ADD COLUMN removed_at           TIMESTAMPTZ,                   -- no longer selected in the installation
    ADD COLUMN inventory_status     TEXT,                          -- QUEUED | RESOLVING | OK | UNSUPPORTED | FAILED
    ADD COLUMN inventory_note       TEXT,
    ADD COLUMN inventory_commit     TEXT,                          -- last commit an automatic refresh was attempted for
    ADD COLUMN inventory_checked_at TIMESTAMPTZ;

-- Every webhook delivery we accepted, so redeliveries are ignored and the dashboard can show recent events.
CREATE TABLE github_webhook_delivery (
    delivery_id     TEXT PRIMARY KEY,                              -- X-GitHub-Delivery
    event           TEXT        NOT NULL,
    action          TEXT,
    installation_id BIGINT,                                        -- GitHub's id
    repository      TEXT,
    status          TEXT        NOT NULL,                          -- QUEUED | IGNORED
    note            TEXT,
    received_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX github_webhook_delivery_received ON github_webhook_delivery (received_at DESC);
