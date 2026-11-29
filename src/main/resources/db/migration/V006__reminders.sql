-- Owner 4. Stable delivery ID and durable retries; no exactly-once claim.
CREATE TABLE reminders (
 id uuid PRIMARY KEY,
 owner_id uuid NOT NULL REFERENCES owners(id),
 text text NOT NULL CHECK (length(text)>0),
 first_at timestamptz NOT NULL,
 next_at timestamptz,
 zone_id text NOT NULL,
 local_time time NOT NULL,
 recurrence text NOT NULL CHECK (recurrence IN ('ONCE','DAILY','WEEKLY')),
 status text NOT NULL CHECK (status IN ('ACTIVE','COMPLETED','CANCELLED')),
 created_at timestamptz NOT NULL DEFAULT now(),
 CHECK ((status='ACTIVE' AND next_at IS NOT NULL) OR (status<>'ACTIVE' AND next_at IS NULL))
);
CREATE INDEX reminders_due ON reminders(next_at,id) WHERE status='ACTIVE';
CREATE TABLE reminder_deliveries (
 id uuid PRIMARY KEY,
 reminder_id uuid NOT NULL REFERENCES reminders(id),
 scheduled_at timestamptz NOT NULL,
 status text NOT NULL CHECK (status IN ('PENDING','SENDING','SENT','FAILED')),
 attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
 next_attempt_at timestamptz,
 last_error jsonb,
 sent_at timestamptz,
 UNIQUE (reminder_id,scheduled_at)
);
CREATE INDEX reminder_deliveries_retry ON reminder_deliveries(next_attempt_at) WHERE status='PENDING';
