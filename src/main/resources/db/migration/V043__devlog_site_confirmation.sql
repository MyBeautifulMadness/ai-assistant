-- The branch update and the Pages deployment finish independently.
ALTER TABLE project_devlog_outbox ADD COLUMN live_at timestamptz;
ALTER TABLE project_devlog_outbox ADD CHECK (live_at IS NULL OR (destination='PAGES' AND state='SENT'));
