-- A weekend can share the previous effective date. Only successful CBR responses
-- are persisted, never a fallback copied from another report day.
CREATE TABLE cbr_usd_rates (
    budget_day date PRIMARY KEY,
    effective_date date NOT NULL CHECK (effective_date <= budget_day),
    rub_per_usd numeric(18, 8) NOT NULL CHECK (rub_per_usd > 0),
    fetched_at timestamptz NOT NULL DEFAULT now()
);
