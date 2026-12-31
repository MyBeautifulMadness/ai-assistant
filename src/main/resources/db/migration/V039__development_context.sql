-- No source text is copied to the ledger. A request records the cumulative set of required paths.
ALTER TABLE project_development_steps ADD COLUMN context_info jsonb
    CHECK (context_info IS NULL OR jsonb_typeof(context_info)='object');
CREATE TABLE project_context_requests (
    task_id uuid PRIMARY KEY REFERENCES project_development_steps(task_id),
    round_no smallint NOT NULL CHECK (round_no BETWEEN 1 AND 2),
    paths jsonb NOT NULL CHECK (jsonb_typeof(paths)='array' AND jsonb_array_length(paths) BETWEEN 1 AND 8),
    origin text NOT NULL CHECK (origin IN ('MODEL','OWNER')),
    created_at timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE project_task_links ADD COLUMN dev_context_source uuid REFERENCES project_context_requests(task_id),
    ADD CHECK (dev_context_source IS NULL OR (stage='DEVELOPMENT' AND dev_retry_of IS NOT NULL));

-- Only an explicit, validated request can resume a no-commit stop. No free-text interpretation.
CREATE OR REPLACE VIEW project_dispatch_candidates AS
    SELECT q.project_id,q.number,q.revision,q.decision,q.decision_version,q.title,q.priority,q.issue_state,
           q.criteria,q.input_bytes,q.blockers,
           CASE WHEN req.task_id IS NOT NULL THEN 'DEVELOPMENT' ELSE q.stage END AS stage,
           q.task_id,q.status,q.resume_at,q.pause_reason,q.error_code,
           p.owner_id,p.repository,p.last_success_at,q.analysis_round,q.analysis_id,q.author_model,q.rework_round,q.feedback_id,
           q.dev_turn,q.dev_commit,
           CASE WHEN req.task_id IS NOT NULL THEN 'CONTEXT' ELSE q.dev_outcome END AS dev_outcome
    FROM project_pipeline q JOIN github_projects p ON p.id=q.project_id
    LEFT JOIN project_context_requests req ON req.task_id=q.task_id AND q.stage='DEVELOPMENT_BLOCKED'
       AND q.dev_outcome='BLOCKED' AND q.status='SUCCEEDED'
       AND EXISTS (SELECT 1 FROM project_development_steps s WHERE s.task_id=q.task_id AND s.files='[]'::jsonb)
    WHERE NOT p.paused AND p.sync_token IS NULL AND p.last_error IS NULL
      AND (q.stage IN ('ANALYSIS','PLAN_REVISION','PLAN_REVIEW','DEVELOPMENT') OR req.task_id IS NOT NULL)
      AND q.criteria>0 AND q.input_bytes<=24000 AND cardinality(q.blockers)=0;
