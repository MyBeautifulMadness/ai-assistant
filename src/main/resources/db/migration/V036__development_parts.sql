-- Up to two parts per approved step, then at most two sandbox repairs.
ALTER TABLE project_task_links DROP CONSTRAINT project_task_links_dev_turn_check,
    ADD CHECK (dev_turn BETWEEN 0 AND 18);

-- Freeze the breakdown along with the first saved commit. Older series keep their original numbering.
ALTER TABLE project_development_steps ADD COLUMN parts jsonb
    CHECK (parts IS NULL OR (jsonb_typeof(parts)='array' AND jsonb_array_length(parts) BETWEEN 1 AND 16));
CREATE VIEW project_development_plans AS
    SELECT l.dev_review, s.parts
    FROM project_task_links l JOIN project_development_steps s ON s.task_id=l.task_id
    WHERE l.dev_turn=1 AND s.parts IS NOT NULL;

CREATE VIEW project_development_positions AS
    SELECT dev_review, pos AS turn,
           (parts->(pos-1)->>'step')::int AS plan_step,
           (parts->(pos-1)->>'index')::int AS part_index,
           (parts->(pos-1)->>'count')::int AS part_count,
           greatest(0,pos-jsonb_array_length(parts)) AS repair_number
    FROM project_development_plans CROSS JOIN LATERAL generate_series(1,jsonb_array_length(parts)+2) AS pos;
