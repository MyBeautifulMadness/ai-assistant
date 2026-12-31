-- Resume a read-only fragment on the same Git commit. Earlier requests had no cursor.
ALTER TABLE project_context_requests ADD COLUMN reading jsonb NOT NULL
    DEFAULT '{"offsets":{},"notes":""}'::jsonb
    CHECK (jsonb_typeof(reading)='object' AND jsonb_typeof(reading->'offsets')='object'
        AND jsonb_typeof(reading->'notes')='string' AND length(reading->>'notes')<=600);
