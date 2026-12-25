-- Historical snapshots predate tool output previews. Keep their counters unchanged.
ALTER TABLE context_measurements
    ADD COLUMN limited_results integer CHECK (limited_results >= 0),
    ADD COLUMN original_tool_results bigint CHECK (original_tool_results >= tool_results);
