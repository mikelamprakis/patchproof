-- Milestone 4: bounded AI repair of builds broken by an upgrade.
-- Repair is opt-in per repository; a provider must also be configured (patchproof.repair.provider).
ALTER TABLE repository ADD COLUMN ai_repair BOOLEAN NOT NULL DEFAULT FALSE;

-- What the repair loop did: provider, attempts with their edits, refused edits and rebuild results, the final
-- diff and the files that need human review. NULL when the build passed or repair was not attempted.
ALTER TABLE remediation_attempt ADD COLUMN repair JSONB;
