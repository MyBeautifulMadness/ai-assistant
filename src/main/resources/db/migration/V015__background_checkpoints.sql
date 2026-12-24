ALTER TABLE tasks DROP CONSTRAINT tasks_source_check;
ALTER TABLE tasks ADD CONSTRAINT tasks_source_check CHECK (source IN ('TELEGRAM','CLI','BACKGROUND'));
ALTER TABLE tasks
    ADD COLUMN resume_at timestamptz,
    ADD COLUMN pause_reason text,
    ADD COLUMN pause_count integer NOT NULL DEFAULT 0 CHECK (pause_count >= 0),
    ADD COLUMN estimate_ms bigint CHECK (estimate_ms IS NULL OR (source='BACKGROUND' AND estimate_ms > 0)),
    ADD COLUMN pending_tool_index integer CHECK (pending_tool_index > 0),
    ADD CHECK (resume_at IS NULL OR (source = 'BACKGROUND' AND status = 'QUEUED')),
    ADD CHECK (pending_tool_index IS NULL OR source = 'BACKGROUND');
CREATE INDEX tasks_background_resume ON tasks(resume_at,created_at)
    WHERE status='QUEUED' AND source='BACKGROUND';
CREATE INDEX llm_budget_unconfirmed_task ON llm_budget_calls(task_id) WHERE state IN ('HELD','UNKNOWN');
