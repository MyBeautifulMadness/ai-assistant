-- Keep the message to edit across restarts. Older deliveries still use sendMessage.
ALTER TABLE telegram_task_deliveries ADD COLUMN waiting_message_id bigint
    CHECK (waiting_message_id > 0);
