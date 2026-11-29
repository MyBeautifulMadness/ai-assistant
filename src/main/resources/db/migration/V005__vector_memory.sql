-- Owner 3. Provisional 1536-dimensional model; change by a new migration before switching model.
CREATE EXTENSION IF NOT EXISTS vector;
CREATE TABLE memory_entries (
 id uuid PRIMARY KEY,
 owner_id uuid NOT NULL,
 source_conversation_id uuid NOT NULL,
 source_task_id uuid NOT NULL,
 text text NOT NULL CHECK (length(text)>0),
 embedding_model text NOT NULL,
 embedding vector(1536) NOT NULL,
 created_at timestamptz NOT NULL DEFAULT now(),
 FOREIGN KEY (owner_id,source_conversation_id,source_task_id) REFERENCES tasks(owner_id,conversation_id,id)
);
CREATE INDEX memory_owner_model ON memory_entries(owner_id,embedding_model);
CREATE INDEX memory_conversation ON memory_entries(owner_id,source_conversation_id,embedding_model);
-- Exact cosine search is sufficient for a small personal corpus; ANN is optional.
