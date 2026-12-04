ALTER TABLE telegram_task_deliveries ADD COLUMN failed_at timestamptz,
 ADD CHECK (sent_at IS NULL OR failed_at IS NULL);

DROP INDEX telegram_deliveries_due;
CREATE INDEX telegram_deliveries_due ON telegram_task_deliveries(next_attempt_at, task_id)
 WHERE sent_at IS NULL AND failed_at IS NULL AND attempts < 8;
