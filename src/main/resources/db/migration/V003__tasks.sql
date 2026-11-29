-- Owner 4. One active worker; claim in a short transaction.
CREATE TABLE tasks (
 id uuid PRIMARY KEY,
 owner_id uuid NOT NULL,
 conversation_id uuid NOT NULL,
 workspace_id uuid NOT NULL,
 cwd text NOT NULL DEFAULT '.',
 source text NOT NULL CHECK (source IN ('TELEGRAM','CLI')),
 idempotency_key text NOT NULL CHECK (length(idempotency_key)>0),
 text text NOT NULL CHECK (length(text) BETWEEN 1 AND 16000),
 status text NOT NULL DEFAULT 'QUEUED' CHECK (status IN ('QUEUED','RUNNING','SUCCEEDED','FAILED')),
 trace_id varchar(32) NOT NULL CHECK (trace_id ~ '^[0-9a-f]{32}$' AND trace_id <> repeat('0',32)),
 traceparent text,
 answer text,
 iterations integer CHECK (iterations > 0),
 error jsonb CHECK (error IS NULL OR jsonb_typeof(error)='object'),
 created_at timestamptz NOT NULL DEFAULT now(),
 started_at timestamptz,
 deadline timestamptz,
 finished_at timestamptz,
 UNIQUE (owner_id,source,idempotency_key),
 UNIQUE (owner_id,conversation_id,id),
 FOREIGN KEY (owner_id,conversation_id,workspace_id) REFERENCES conversations(owner_id,id,workspace_id),
 CHECK ((status='QUEUED' AND started_at IS NULL AND deadline IS NULL AND finished_at IS NULL AND answer IS NULL AND error IS NULL AND iterations IS NULL)
     OR (status='RUNNING' AND started_at IS NOT NULL AND deadline IS NOT NULL AND finished_at IS NULL AND answer IS NULL AND error IS NULL AND iterations IS NULL)
     OR (status='SUCCEEDED' AND started_at IS NOT NULL AND deadline IS NOT NULL AND finished_at IS NOT NULL AND answer IS NOT NULL AND error IS NULL AND iterations IS NOT NULL)
     OR (status='FAILED' AND started_at IS NOT NULL AND deadline IS NOT NULL AND finished_at IS NOT NULL AND answer IS NULL AND error IS NOT NULL AND iterations IS NULL)),
 CHECK (deadline IS NULL OR deadline > started_at),
 CHECK (finished_at IS NULL OR finished_at >= started_at)
);
CREATE INDEX tasks_fifo ON tasks(created_at,id) WHERE status='QUEUED';
CREATE INDEX tasks_conversation_order ON tasks(owner_id,conversation_id,created_at DESC,id DESC);
-- Defensive guarantee: only one task RUNNING in the whole MVP instance.
CREATE UNIQUE INDEX tasks_single_running ON tasks ((1)) WHERE status='RUNNING';
