-- Leave earlier multiplier-based estimates unchanged and out of the new calibration history.
ALTER TABLE context_measurements
    ADD COLUMN calibration_profile text,
    ADD COLUMN offset_tokens integer;

CREATE INDEX context_calibration_profile ON context_measurements(calibration_profile, call_id)
    WHERE calibration_profile IS NOT NULL;
