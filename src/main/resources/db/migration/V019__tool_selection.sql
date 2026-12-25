-- Earlier snapshots have no record of the schemas sent to the model.
ALTER TABLE context_measurements
    ADD COLUMN dynamic_tools boolean,
    ADD COLUMN available_tools integer CHECK (available_tools >= 0),
    ADD COLUMN sent_tools text,
    ADD COLUMN full_definition_tokens integer CHECK (full_definition_tokens >= tool_definitions);
