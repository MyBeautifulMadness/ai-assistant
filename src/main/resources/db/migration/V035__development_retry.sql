-- A retry gets a new task and budget reservation. The original task and bill stay immutable.
ALTER TABLE project_task_links ADD COLUMN dev_retry_of uuid UNIQUE REFERENCES project_task_links(task_id),
    ADD CHECK (dev_retry_of IS NULL OR (stage='DEVELOPMENT' AND dev_retry_of<>task_id));
DROP INDEX project_step_once;
CREATE UNIQUE INDEX project_step_once ON project_task_links
    (project_id,number,revision,stage,decision_version,analysis_round,rework_round,dev_turn)
    WHERE rereview_of IS NULL AND dev_retry_of IS NULL;

CREATE VIEW project_dispatch_candidates AS
    SELECT q.project_id,q.number,q.revision,q.decision,q.decision_version,q.title,q.priority,q.issue_state,
           q.criteria,q.input_bytes,q.blockers,q.stage,q.task_id,q.status,q.resume_at,q.pause_reason,q.error_code,
           p.owner_id,p.repository,p.last_success_at,q.analysis_round,q.analysis_id,q.author_model,q.rework_round,q.feedback_id,
           q.dev_turn,q.dev_commit,q.dev_outcome FROM project_pipeline q
    JOIN github_projects p ON p.id=q.project_id
    WHERE NOT p.paused AND p.sync_token IS NULL AND p.last_error IS NULL
      AND q.stage IN ('ANALYSIS','PLAN_REVISION','PLAN_REVIEW','DEVELOPMENT') AND q.criteria>0
      AND q.input_bytes<=24000 AND cardinality(q.blockers)=0;

CREATE OR REPLACE VIEW project_dispatchable AS
    SELECT * FROM project_dispatch_candidates WHERE status IS NULL OR status IN ('QUEUED','RUNNING');
