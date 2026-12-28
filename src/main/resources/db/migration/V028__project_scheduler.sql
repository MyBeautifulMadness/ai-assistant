-- Project jobs share the durable worker but never occupy a personal chat number.
ALTER TABLE conversations ADD COLUMN project_id uuid UNIQUE REFERENCES github_projects(id),
    ALTER COLUMN dialog_number DROP NOT NULL,
    ADD CHECK ((project_id IS NULL) = (dialog_number IS NOT NULL));
DROP TRIGGER conversations_allocate_number ON conversations;
CREATE TRIGGER conversations_allocate_number BEFORE INSERT ON conversations
    FOR EACH ROW WHEN (NEW.project_id IS NULL) EXECUTE FUNCTION assign_dialog_number();

ALTER TABLE project_task_links
    ADD COLUMN stage text NOT NULL DEFAULT 'ANALYSIS' CHECK (stage IN ('ANALYSIS','DEVELOPMENT','REVIEW')),
    ADD COLUMN decision_version bigint CHECK (decision_version > 0);
CREATE UNIQUE INDEX project_step_once ON project_task_links(project_id,number,revision,stage,decision_version);
CREATE INDEX project_step_history ON project_task_links(project_id,number,revision);

-- Only the trusted delivery integration can record a verified PR and commit for a closed revision.
-- Neither Issue labels, a model answer nor a GitHub close event can create this evidence.
CREATE TABLE project_deliveries (
    project_id uuid NOT NULL,
    number integer NOT NULL,
    revision integer NOT NULL,
    pull_request integer NOT NULL CHECK (pull_request > 0),
    merge_commit text NOT NULL CHECK (merge_commit ~ '^[0-9a-f]{40}$'),
    verified_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (project_id,number,revision),
    FOREIGN KEY (project_id,number,revision) REFERENCES project_issue_versions(project_id,number,revision)
);

CREATE VIEW project_finished AS
    SELECT b.project_id, b.number, b.revision
    FROM project_backlog b JOIN project_deliveries d USING (project_id,number,revision)
    WHERE b.content->>'state'='closed' AND b.content->>'stateReason'='completed';

-- Derive the next stage from committed tasks. No separate "advance stage" transaction after a crash.
CREATE VIEW project_pipeline AS
    SELECT b.project_id, b.number, b.revision, b.decision, v.decision_version,
           b.content->>'title' AS title, b.content->>'priority' AS priority,
           b.content->>'state' AS issue_state, jsonb_array_length(b.content->'criteria') AS criteria,
           octet_length(b.content::text) AS input_bytes,
           ARRAY(SELECT d.blocked_by FROM project_dependencies d
                 WHERE d.project_id=b.project_id AND d.number=b.number
                   AND NOT EXISTS (SELECT 1 FROM project_finished f
                                   WHERE f.project_id=d.project_id AND f.number=d.blocked_by)
                 ORDER BY 1) AS blockers,
           CASE WHEN f.number IS NOT NULL THEN 'DONE'
                WHEN b.content->>'state'='closed' THEN 'CLOSED'
                WHEN b.decision<>'APPROVED' THEN 'BACKLOG'
                WHEN last_step.status IS DISTINCT FROM 'SUCCEEDED' THEN coalesce(last_step.stage,'ANALYSIS')
                WHEN last_step.stage='ANALYSIS' THEN 'DEVELOPMENT'
                WHEN last_step.stage='DEVELOPMENT' THEN 'REVIEW'
                ELSE 'DELIVERY' END AS stage,
           last_step.task_id, last_step.status, last_step.resume_at, last_step.pause_reason,
           last_step.error_code
    FROM project_backlog b JOIN project_issue_versions v USING(project_id,number,revision)
    LEFT JOIN project_finished f USING(project_id,number,revision)
    LEFT JOIN LATERAL (
        SELECT l.task_id,l.stage,t.status,t.resume_at,t.pause_reason,t.error->>'code' AS error_code
        FROM project_task_links l JOIN tasks t ON t.id=l.task_id
        WHERE l.project_id=b.project_id AND l.number=b.number AND l.revision=b.revision
          AND (l.decision_version IS NULL OR l.decision_version=v.decision_version OR t.status='SUCCEEDED')
        ORDER BY t.created_at DESC,t.id DESC LIMIT 1
    ) last_step ON true;

CREATE VIEW project_dispatchable AS
    SELECT q.*,p.owner_id,p.repository,p.last_success_at FROM project_pipeline q
    JOIN github_projects p ON p.id=q.project_id
    WHERE NOT p.paused AND p.sync_token IS NULL AND p.last_error IS NULL
      AND q.stage='ANALYSIS' AND q.criteria>0 AND q.input_bytes<=24000 AND cardinality(q.blockers)=0
      AND (q.status IS NULL OR q.status IN ('QUEUED','RUNNING'));
