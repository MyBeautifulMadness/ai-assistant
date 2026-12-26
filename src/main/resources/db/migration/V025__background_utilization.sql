-- Observe demand even on days without billable work. No prompt or response content.
CREATE TABLE background_observations (
    budget_day date NOT NULL,
    slot bigint NOT NULL,
    healthy boolean NOT NULL,
    demand boolean NOT NULL,
    owner_busy boolean NOT NULL,
    PRIMARY KEY (budget_day, slot)
);

ALTER TABLE tasks
    ADD COLUMN background_purpose text,
    ADD COLUMN prior_run_ms bigint NOT NULL DEFAULT 0 CHECK (prior_run_ms >= 0);
CREATE INDEX background_completed ON tasks(finished_at)
    WHERE source='BACKGROUND' AND status IN ('SUCCEEDED', 'FAILED');
CREATE INDEX background_task_cost ON llm_budget_calls(task_id) WHERE workload='BACKGROUND';
CREATE INDEX background_recent_chat ON llm_budget_calls(budget_day, started_at DESC, id DESC)
    WHERE workload='BACKGROUND' AND state='SETTLED' AND operation='CHAT' AND cost_usd > 0;
