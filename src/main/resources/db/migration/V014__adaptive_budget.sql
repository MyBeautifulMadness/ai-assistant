-- Single owner and shared budget. Never copy task text into the accounting tables.
CREATE TABLE llm_owner_activity (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    last_request timestamptz NOT NULL,
    extra_since timestamptz CHECK (extra_since <= last_request)
);

-- Deadlines bound waiting for a worker, never release an uncertain monetary hold.
ALTER TABLE llm_budget_calls ADD COLUMN task_deadline timestamptz;

CREATE INDEX llm_budget_background_starts ON llm_budget_calls(model, started_at DESC)
    WHERE workload = 'BACKGROUND';
CREATE INDEX llm_budget_model_finishes ON llm_budget_calls(model, finished_at DESC)
    WHERE state IN ('SETTLED', 'UNKNOWN');
CREATE INDEX llm_budget_active ON llm_budget_calls(started_at) WHERE state = 'HELD';
