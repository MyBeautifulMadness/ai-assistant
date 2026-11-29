-- Owner 3. Sequence is allocated atomically by the memory service.
CREATE TABLE conversations (
 id uuid PRIMARY KEY,
 owner_id uuid NOT NULL REFERENCES owners(id),
 workspace_id uuid NOT NULL,
 title text NOT NULL,
 created_at timestamptz NOT NULL DEFAULT now(),
 next_sequence bigint NOT NULL DEFAULT 1 CHECK (next_sequence > 0),
 UNIQUE (owner_id,id),
 UNIQUE (owner_id,id,workspace_id),
 FOREIGN KEY (owner_id,workspace_id) REFERENCES workspaces(owner_id,id)
);
CREATE INDEX conversations_owner_order ON conversations(owner_id,created_at DESC,id DESC);
