-- Validation corrections are separate tasks with their own ledger entries.
ALTER TABLE project_task_links ADD COLUMN dev_correction smallint NOT NULL DEFAULT 0
    CHECK (dev_correction BETWEEN 0 AND 2),
    ADD CHECK (dev_correction=0 OR (stage='DEVELOPMENT' AND dev_retry_of IS NOT NULL));

-- Only completed parts can publish a refinement. Retain all earlier snapshots.
CREATE OR REPLACE VIEW project_development_plans AS
    SELECT DISTINCT ON (l.dev_review) l.dev_review, s.parts
    FROM project_task_links l JOIN project_development_steps s ON s.task_id=l.task_id
    WHERE s.parts IS NOT NULL AND s.outcome <> 'BLOCKED'
    ORDER BY l.dev_review,l.dev_turn DESC;
