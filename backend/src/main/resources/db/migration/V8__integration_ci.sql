-- Integration tests can also run in the operator's own CI: PatchProof starts a GitHub Actions workflow and reads
-- its results. The workflow run is stored as soon as it exists, so a restart can cancel one that was left behind.

ALTER TABLE integration_setup DROP CONSTRAINT integration_setup_environment_check;
ALTER TABLE integration_setup ADD CONSTRAINT integration_setup_environment_check CHECK (environment IN ('CONTAINERS', 'CI'));

ALTER TABLE integration_run ADD COLUMN ci_repository TEXT;
ALTER TABLE integration_run ADD COLUMN ci_run_id BIGINT;
ALTER TABLE integration_run ADD COLUMN ci_url TEXT;
