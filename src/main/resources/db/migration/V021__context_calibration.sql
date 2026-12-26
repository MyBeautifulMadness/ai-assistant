-- NULL marks older, byte-based estimates and calls with no prepared chat context.
ALTER TABLE context_measurements
    ADD COLUMN jtokkit_input integer,
    ADD COLUMN calibration_permille integer,
    ADD COLUMN calibration_samples integer,
    ADD COLUMN margin_percent integer;

CREATE INDEX llm_budget_calibration ON llm_budget_calls(model, finished_at DESC, id DESC)
    WHERE operation = 'CHAT' AND state = 'SETTLED' AND input_tokens > 0;
