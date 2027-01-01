-- An owner can restore an omitted file before the first supplemental request.
-- Do not charge a new round or append a ninth path. The full target lives in reading.edit.
ALTER TABLE project_context_requests
    DROP CONSTRAINT project_context_requests_origin_check,
    DROP CONSTRAINT project_context_requests_round_no_check,
    DROP CONSTRAINT project_context_requests_paths_check,
    ADD CHECK (origin IN ('MODEL','OWNER','RECOVERY')),
    ADD CHECK (round_no BETWEEN 1 AND 2 OR (round_no=0 AND origin='OWNER')),
    ADD CHECK (jsonb_typeof(paths)='array' AND
               ((round_no=0 AND jsonb_array_length(paths)=0) OR
                (round_no>0 AND jsonb_array_length(paths) BETWEEN 1 AND 8))),
    ADD CHECK ((origin<>'RECOVERY' AND round_no<>0) OR
               coalesce(length(reading->>'edit') BETWEEN 1 AND 166,false));
