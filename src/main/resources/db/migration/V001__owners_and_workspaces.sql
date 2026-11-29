-- Owner 4 / G04. Provision the single owner and workspace explicitly; no seeded credentials.
CREATE TABLE owners (
 id uuid PRIMARY KEY,
 created_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE workspaces (
 id uuid PRIMARY KEY,
 owner_id uuid NOT NULL REFERENCES owners(id),
 label text NOT NULL,
 created_at timestamptz NOT NULL DEFAULT now(),
 UNIQUE (owner_id,id)
);
CREATE TABLE channel_identities (
 owner_id uuid NOT NULL REFERENCES owners(id),
 channel text NOT NULL CHECK (channel IN ('TELEGRAM','CLI')),
 external_subject text NOT NULL,
 delivery_chat_id text,
 PRIMARY KEY (channel,external_subject),
 UNIQUE (owner_id,channel)
);
