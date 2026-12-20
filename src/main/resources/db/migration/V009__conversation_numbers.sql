-- Keep the existing menu positions on upgrade. A number never moves to a different chat.
ALTER TABLE conversations ADD COLUMN dialog_number bigint, ADD COLUMN deleted_at timestamptz;
WITH numbered AS (
    SELECT id, row_number() OVER (PARTITION BY owner_id ORDER BY created_at DESC, id DESC) AS n
    FROM conversations
)
UPDATE conversations c SET dialog_number = numbered.n FROM numbered WHERE c.id = numbered.id;
ALTER TABLE conversations ALTER COLUMN dialog_number SET NOT NULL,
    ADD CHECK (dialog_number > 0), ADD UNIQUE (owner_id, dialog_number);

ALTER TABLE owners ADD COLUMN last_dialog_number bigint NOT NULL DEFAULT 0;
UPDATE owners o SET last_dialog_number = (
    SELECT COALESCE(max(dialog_number), 0) FROM conversations WHERE owner_id = o.id
);

CREATE FUNCTION assign_dialog_number() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE owners SET last_dialog_number = last_dialog_number + 1
    WHERE id = NEW.owner_id RETURNING last_dialog_number INTO NEW.dialog_number;
    RETURN NEW;
END;
$$;
CREATE TRIGGER conversations_allocate_number BEFORE INSERT ON conversations
FOR EACH ROW EXECUTE FUNCTION assign_dialog_number();
