-- Exact token counts already belong to the call ledger. Keep its local input estimate
-- separately so that a legacy call or one with no cache statistics stays distinguishable.
CREATE TABLE context_measurements (
    call_id uuid PRIMARY KEY REFERENCES llm_budget_calls(id) ON DELETE CASCADE,
    purpose text NOT NULL,
    cache_read_reported boolean NOT NULL,
    window_tokens integer,
    reserved_output_tokens integer,
    threshold_percent integer,
    instructions integer,
    tool_definitions integer,
    history integer,
    tool_results integer,
    memory integer,
    summary integer,
    framing integer,
    compaction_rounds integer,
    initial_input bigint
);
CREATE INDEX llm_budget_chat_task ON llm_budget_calls(task_id, started_at DESC) WHERE operation = 'CHAT';
