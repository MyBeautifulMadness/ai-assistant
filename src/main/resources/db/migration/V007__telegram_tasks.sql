CREATE TABLE telegram_dialogs (
 owner_id uuid PRIMARY KEY,
 conversation_id uuid NOT NULL,
 FOREIGN KEY (owner_id, conversation_id) REFERENCES conversations(owner_id, id)
);

CREATE TABLE telegram_task_deliveries (
 task_id uuid PRIMARY KEY REFERENCES tasks(id),
 chat_id bigint NOT NULL CHECK (chat_id > 0),
 attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
 next_attempt_at timestamptz NOT NULL DEFAULT now(),
 sent_at timestamptz
);
CREATE INDEX telegram_deliveries_due ON telegram_task_deliveries(next_attempt_at, task_id)
 WHERE sent_at IS NULL AND attempts < 8;
