-- One shared allowance across all workers and channels of this assistant.
CREATE TABLE llm_budget_days (
    budget_day date PRIMARY KEY,
    limit_usd numeric NOT NULL CHECK (limit_usd > 0)
);

-- A committed hold survives a process crash or rollback of the calling task.
-- No FK to tasks: deleting a conversation must not refund billed calls.
CREATE TABLE llm_budget_calls (
    id uuid PRIMARY KEY,
    budget_day date NOT NULL REFERENCES llm_budget_days,
    task_id uuid NOT NULL,
    workload text NOT NULL CHECK (workload IN ('OWNER', 'BACKGROUND')),
    model text NOT NULL,
    operation text NOT NULL CHECK (operation IN ('CHAT', 'EMBED')),
    started_at timestamptz NOT NULL,
    finished_at timestamptz,
    state text NOT NULL CHECK (state IN ('HELD', 'SETTLED', 'UNKNOWN', 'REJECTED')),
    maximum_usd numeric NOT NULL CHECK (maximum_usd >= 0),
    cost_usd numeric CHECK (cost_usd >= 0),
    input_tokens bigint CHECK (input_tokens >= 0),
    cached_tokens bigint CHECK (cached_tokens >= 0),
    write_tokens bigint CHECK (write_tokens >= 0),
    output_tokens bigint CHECK (output_tokens >= 0),
    CHECK ((state = 'HELD') = (finished_at IS NULL)),
    CHECK ((state IN ('SETTLED', 'REJECTED')) = (cost_usd IS NOT NULL)),
    CHECK (state <> 'REJECTED' OR cost_usd = 0),
    CHECK (cached_tokens + write_tokens <= input_tokens)
);
CREATE INDEX llm_budget_calls_day ON llm_budget_calls(budget_day);
