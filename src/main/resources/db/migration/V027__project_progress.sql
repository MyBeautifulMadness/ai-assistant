CREATE TABLE project_progress (
    entry_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    owner_id uuid NOT NULL,
    project_key varchar(48) NOT NULL CHECK (project_key <> ''),
    conversation_id uuid NOT NULL,
    request_key text NOT NULL,
    kind text NOT NULL CHECK (kind IN ('done','file','decision','issue','next')),
    description text NOT NULL CHECK (length(description) BETWEEN 1 AND 600),
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (owner_id, request_key),
    FOREIGN KEY (owner_id, conversation_id, project_key)
        REFERENCES conversations (owner_id, id, project_key)
);
CREATE INDEX progress_by_project ON project_progress(owner_id, project_key, entry_id DESC);
