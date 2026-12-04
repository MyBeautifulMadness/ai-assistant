package com.aiassistant.interfaces.telegram;

import com.aiassistant.contracts.memory.Conversation;
import com.aiassistant.contracts.memory.ConversationService;
import com.aiassistant.contracts.task.Channel;
import com.aiassistant.contracts.task.SubmitTaskRequest;
import com.aiassistant.contracts.task.TaskService;
import com.aiassistant.contracts.task.TaskView;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Service
class TelegramTasks {
    private final JdbcTemplate db;
    private final ConversationService conversations;
    private final TaskService tasks;

    TelegramTasks(JdbcTemplate db, ConversationService conversations, TaskService tasks) {
        this.db = db;
        this.conversations = conversations;
        this.tasks = tasks;
    }

    @Transactional
    TaskView enqueue(UUID owner, long chat, long update, String text) {
        String key = Long.toString(update);
        var existing = db.queryForList("""
            SELECT conversation_id FROM tasks
            WHERE owner_id = ? AND source = 'TELEGRAM' AND idempotency_key = ?
            """, UUID.class, owner, key);
        UUID conversation = existing.isEmpty() ? current(owner).getId() : existing.getFirst();
        TaskView task = tasks.submit(owner, new SubmitTaskRequest(conversation, text, Channel.TELEGRAM, key));
        db.update("""
            INSERT INTO telegram_task_deliveries (task_id, chat_id) VALUES (?, ?)
            ON CONFLICT (task_id) DO NOTHING
            """, task.getId(), chat);
        return task;
    }

    @Transactional
    Conversation current(UUID owner) {
        db.queryForObject("SELECT id FROM owners WHERE id = ? FOR UPDATE", UUID.class, owner);
        var selection = db.queryForList("SELECT conversation_id FROM telegram_dialogs WHERE owner_id = ?", UUID.class, owner);
        return selection.isEmpty() ? create(owner, "Telegram") : conversations.get(owner, selection.getFirst());
    }

    @Transactional
    Conversation create(UUID owner, String title) {
        return save(owner, conversations.create(owner, title));
    }

    @Transactional
    Conversation select(UUID owner, UUID id) {
        return save(owner, conversations.get(owner, id));
    }

    List<Delivery> due(UUID owner, long chat) {
        return db.query("""
            SELECT d.task_id, d.chat_id, d.attempts
            FROM telegram_task_deliveries d JOIN tasks t ON t.id = d.task_id
            WHERE t.owner_id = ? AND d.chat_id = ? AND t.source = 'TELEGRAM' AND t.status IN ('SUCCEEDED', 'FAILED')
              AND d.sent_at IS NULL AND d.failed_at IS NULL AND d.attempts < 8 AND d.next_attempt_at <= now()
            ORDER BY d.next_attempt_at, d.task_id LIMIT 10
            """, (rs, row) -> new Delivery(rs.getObject("task_id", UUID.class),
                rs.getLong("chat_id"), rs.getInt("attempts")), owner, chat);
    }

    void sent(Delivery delivery) {
        db.update("""
            UPDATE telegram_task_deliveries SET sent_at = now()
            WHERE task_id = ? AND sent_at IS NULL AND failed_at IS NULL
            """,
            delivery.taskId());
    }

    void retry(Delivery delivery, long delaySeconds) {
        db.update("""
            UPDATE telegram_task_deliveries SET attempts = attempts + 1,
                next_attempt_at = now() + (? * INTERVAL '1 second'),
                failed_at = CASE WHEN attempts + 1 >= 8 THEN now() END
            WHERE task_id = ? AND sent_at IS NULL AND failed_at IS NULL
            """, delaySeconds, delivery.taskId());
    }

    void abandon(Delivery delivery) {
        db.update("""
            UPDATE telegram_task_deliveries SET attempts = attempts + 1, failed_at = now()
            WHERE task_id = ? AND sent_at IS NULL AND failed_at IS NULL
            """, delivery.taskId());
    }

    private Conversation save(UUID owner, Conversation conversation) {
        db.update("""
            INSERT INTO telegram_dialogs (owner_id, conversation_id) VALUES (?, ?)
            ON CONFLICT (owner_id) DO UPDATE SET conversation_id = EXCLUDED.conversation_id
            """, owner, conversation.getId());
        return conversation;
    }

    record Delivery(UUID taskId, long chatId, int attempts) {}
}
