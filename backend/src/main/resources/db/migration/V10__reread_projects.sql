-- PatchProof now covers every project in a repository. Repositories whose inventory was taken before that are read
-- again at the next sync, so a frontend/ next to the known backend/ is found without waiting for a push.
UPDATE repository SET inventory_commit = NULL WHERE source = 'GITHUB_APP' AND removed_at IS NULL;
