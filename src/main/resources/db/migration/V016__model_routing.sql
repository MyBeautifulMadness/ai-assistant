-- Routing audit contains no prompts, credentials or message content.
ALTER TABLE llm_budget_calls
    ADD COLUMN routing_reason text,
    ADD COLUMN estimated_usd numeric CHECK (estimated_usd >= 0);

-- A short lease permits retries after a failed Telegram send or process restart.
ALTER TABLE llm_budget_days
    ADD COLUMN stop_notice_after timestamptz,
    ADD COLUMN stop_notice_sent_at timestamptz;
