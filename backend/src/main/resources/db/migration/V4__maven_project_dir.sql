-- Where the Maven project lives inside a repository ('' = the root). project_dir is the operator's override;
-- detected_project_dir is what the last automatic inventory found. Effective: COALESCE(project_dir, detected, '').
ALTER TABLE repository
    ADD COLUMN project_dir          TEXT,
    ADD COLUMN detected_project_dir TEXT;
