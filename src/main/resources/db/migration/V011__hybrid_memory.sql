-- Existing facts keep their text, source, vector and UUID. Never reuse a deleted menu number.
ALTER TABLE memory_entries
    ADD COLUMN memory_number bigint GENERATED ALWAYS AS IDENTITY UNIQUE,
    ADD COLUMN fact_key text,
    ADD COLUMN search_words text[] GENERATED ALWAYS AS (
        tsvector_to_array(to_tsvector('pg_catalog.russian'::regconfig, text))
    ) STORED,
    ADD UNIQUE (owner_id, fact_key);
