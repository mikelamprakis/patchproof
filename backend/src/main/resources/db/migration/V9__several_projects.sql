-- A repository can hold several projects (backend/ + frontend/). Each is inventoried, patched and built on its own;
-- snapshots, findings and pull requests stay one per repository.
CREATE TABLE repository_project (
    repository_id BIGINT  NOT NULL REFERENCES repository (id) ON DELETE CASCADE,
    dir           TEXT    NOT NULL,                  -- '' = the repository root
    ecosystem     TEXT    NOT NULL,
    enabled       BOOLEAN NOT NULL DEFAULT TRUE,     -- the operator's choice
    present       BOOLEAN NOT NULL DEFAULT TRUE,     -- found by the last inventory
    build_command TEXT,                              -- NULL = the repository's (first project only) or the default
    status        TEXT,                              -- OK, FAILED; NULL before the first inventory
    note          TEXT,
    PRIMARY KEY (repository_id, dir, ecosystem)
);

INSERT INTO repository_project (repository_id, dir, ecosystem, status)
SELECT r.id, COALESCE(r.project_dir, r.detected_project_dir, ''), s.ecosystem, 'OK'
FROM repository r JOIN dependency_snapshot s ON s.id = r.current_snapshot_id;

-- resolved_commit: set when a project could not be read at the snapshot's commit, so an earlier result was kept.
ALTER TABLE snapshot_module
    ADD COLUMN project_dir     TEXT NOT NULL DEFAULT '',
    ADD COLUMN ecosystem       TEXT,
    ADD COLUMN resolved_commit TEXT;
UPDATE snapshot_module m
SET ecosystem = s.ecosystem, project_dir = COALESCE(r.project_dir, r.detected_project_dir, '')
FROM dependency_snapshot s JOIN repository r ON r.id = s.repository_id
WHERE s.id = m.snapshot_id;
ALTER TABLE snapshot_module
    ALTER COLUMN ecosystem SET NOT NULL,
    DROP CONSTRAINT snapshot_module_snapshot_id_coordinates_key,
    ADD UNIQUE (snapshot_id, project_dir, ecosystem, coordinates);

ALTER TABLE finding_occurrence ADD COLUMN project_dir TEXT NOT NULL DEFAULT '';
UPDATE finding_occurrence o
SET project_dir = COALESCE(r.project_dir, r.detected_project_dir, '')
FROM dependency_snapshot s JOIN repository r ON r.id = s.repository_id
WHERE s.id = o.snapshot_id;
ALTER TABLE finding_occurrence
    DROP CONSTRAINT finding_occurrence_pkey,
    ADD PRIMARY KEY (finding_id, snapshot_id, project_dir, module, path);

-- Repositories whose other projects were left out so far: the next sync takes their inventory again.
UPDATE repository SET inventory_commit = NULL WHERE inventory_note LIKE '%not covered: other projects%';
