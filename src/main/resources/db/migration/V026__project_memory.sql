-- The empty key preserves the shared memory of all pre-existing conversations.
ALTER TABLE conversations
    ADD COLUMN project_key varchar(48) NOT NULL DEFAULT '',
    ADD UNIQUE (owner_id, id, project_key);

ALTER TABLE memory_entries
    ADD COLUMN project_key varchar(48) NOT NULL DEFAULT '',
    DROP CONSTRAINT memory_entries_owner_id_fact_key_key,
    ADD UNIQUE (owner_id, project_key, fact_key),
    ADD FOREIGN KEY (owner_id, source_conversation_id, project_key)
        REFERENCES conversations (owner_id, id, project_key);
