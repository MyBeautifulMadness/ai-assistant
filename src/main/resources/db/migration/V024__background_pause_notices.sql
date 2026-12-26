CREATE TABLE llm_budget_notices (
    budget_day date NOT NULL,
    reason text NOT NULL CHECK (reason IN ('BELOW_3_PERCENT', 'SOL_RESERVE')),
    retry_after timestamptz NOT NULL,
    sent_at timestamptz,
    PRIMARY KEY (budget_day, reason)
);

-- Preserve delivered notices and outstanding leases across an in-place update.
INSERT INTO llm_budget_notices (budget_day, reason, retry_after, sent_at)
SELECT budget_day, 'BELOW_3_PERCENT', coalesce(stop_notice_after, stop_notice_sent_at), stop_notice_sent_at
FROM llm_budget_days WHERE stop_notice_after IS NOT NULL OR stop_notice_sent_at IS NOT NULL;
