-- Codex account quota snapshots. Never store account IDs, OAuth data or raw RPC responses.
CREATE TABLE codex_limit_samples (
    observed_at timestamptz PRIMARY KEY,
    plan text,
    five_hour_used smallint CHECK (five_hour_used BETWEEN 0 AND 100),
    five_hour_reset timestamptz,
    weekly_used smallint CHECK (weekly_used BETWEEN 0 AND 100),
    weekly_reset timestamptz,
    idea_running boolean,
    CHECK (five_hour_used IS NOT NULL OR weekly_used IS NOT NULL)
);
