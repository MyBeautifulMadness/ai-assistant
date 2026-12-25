-- NULL keeps historical measurements with no explicit write counter distinguishable from zero.
ALTER TABLE context_measurements
    ADD COLUMN cache_write_reported boolean,
    ADD COLUMN cache_savings_usd numeric;
