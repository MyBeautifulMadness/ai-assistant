package com.aiassistant.memory;

import com.aiassistant.config.OwnerIdentity;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.common.Page;
import com.aiassistant.contracts.common.PageRequest;
import com.aiassistant.contracts.llm.Message;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.contracts.memory.Conversation;
import com.aiassistant.contracts.memory.ConversationService;
import com.aiassistant.contracts.memory.StoredMessage;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
class JdbcConversationService implements ConversationService {
    private static final RowMapper<Conversation> CONVERSATION = (rs, row) -> new Conversation(
        rs.getObject("id", UUID.class), rs.getObject("owner_id", UUID.class), rs.getLong("dialog_number"), rs.getString("title"),
        rs.getObject("created_at", OffsetDateTime.class).toInstant());

    private final JdbcTemplate db;
    private final OwnerIdentity owner;

    JdbcConversationService(JdbcTemplate db, OwnerIdentity owner) {
        this.db = db;
        this.owner = owner;
    }

    private static String validTitle(String title) {
        if (title == null || title.isBlank() || title.length() > 200 || title.indexOf(0) >= 0) {
            throw error(ErrorCode.INVALID_ARGUMENT, "Введите название от 1 до 200 символов.");
        }
        return title.strip().replaceAll("\\R+", " ");
    }

    @Override
    public Conversation create(UUID ownerId, String title) {
        UUID workspace = owner.workspaceFor(ownerId)
            .orElseThrow(() -> error(ErrorCode.NOT_FOUND, "Workspace not found"));
        String name = validTitle(title);
        String project = projectKey(name);
        return db.queryForObject("""
            INSERT INTO conversations (id, owner_id, workspace_id, title, project_key) VALUES (?, ?, ?, ?, ?)
            RETURNING id, owner_id, dialog_number, title, created_at
            """, CONVERSATION, UUID.randomUUID(), ownerId, workspace, name, project);
    }

    private static String projectKey(String name) {
        if (!name.startsWith("#")) return "";
        String tag = name.substring(1).split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        if (!tag.matches("[a-zа-яё0-9_-]{1,48}")) {
            throw error(ErrorCode.INVALID_ARGUMENT, "Метка проекта должна содержать 1–48 букв, цифр, дефисов или подчёркиваний.");
        }
        return tag;
    }

    @Override
    public Conversation get(UUID ownerId, UUID conversationId) {
        return db.query("""
            SELECT * FROM conversations WHERE owner_id = ? AND id = ? AND deleted_at IS NULL
            """, CONVERSATION, ownerId, conversationId).stream().findFirst()
            .orElseThrow(JdbcConversationService::notFound);
    }

    @Override
    public Conversation byNumber(UUID ownerId, long number) {
        return db.query("""
            SELECT * FROM conversations WHERE owner_id = ? AND dialog_number = ? AND deleted_at IS NULL
            """, CONVERSATION, ownerId, number).stream().findFirst().orElseThrow(JdbcConversationService::notFound);
    }

    @Override
    public Conversation rename(UUID ownerId, long number, String title) {
        String project = db.queryForList("""
            SELECT project_key FROM conversations WHERE owner_id = ? AND dialog_number = ? AND deleted_at IS NULL
            """, String.class, ownerId, number).stream().findFirst().orElseThrow(JdbcConversationService::notFound);
        String name = validTitle(title);
        if (!project.isEmpty() && !name.startsWith("#")) name = validTitle("#" + project + " " + name);
        if (!project.equals(projectKey(name))) {
            throw error(ErrorCode.INVALID_ARGUMENT, "Чтобы сменить проект, создайте новый диалог через /new.");
        }
        return db.query("""
            UPDATE conversations SET title = ? WHERE owner_id = ? AND dialog_number = ? AND deleted_at IS NULL
            RETURNING *
            """, CONVERSATION, name, ownerId, number).stream().findFirst()
            .orElseThrow(JdbcConversationService::notFound);
    }

    @Override
    @Transactional
    public void delete(UUID ownerId, long number) {
        // Serialize with Telegram selection, then exclude submissions for this conversation.
        db.queryForList("SELECT id FROM owners WHERE id = ? FOR UPDATE", UUID.class, ownerId);
        UUID id = db.queryForList("""
            SELECT id FROM conversations WHERE owner_id = ? AND dialog_number = ? AND deleted_at IS NULL FOR UPDATE
            """, UUID.class, ownerId, number).stream().findFirst().orElseThrow(JdbcConversationService::notFound);
        if (Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM tasks WHERE conversation_id = ? AND status IN ('QUEUED','RUNNING'))
            """, Boolean.class, id))) {
            throw error(ErrorCode.CONFLICT, "Дождитесь завершения задач диалога и повторите удаление.");
        }
        db.update("DELETE FROM telegram_dialogs WHERE owner_id = ? AND conversation_id = ?", ownerId, id);
        db.update("DELETE FROM telegram_task_deliveries WHERE task_id IN (SELECT id FROM tasks WHERE conversation_id = ?)", id);
        db.update("DELETE FROM context_summaries WHERE conversation_id = ?", id);
        db.update("DELETE FROM messages WHERE conversation_id = ?", id);
        // Preserve the foreign keys of saved facts and the deduplication keys of completed tasks.
        db.update("""
            UPDATE tasks SET text = '[deleted]', answer = CASE WHEN status = 'SUCCEEDED' THEN '' END,
                error = CASE WHEN status = 'FAILED' THEN '{"code":"NOT_FOUND","message":"Deleted","retryable":false}'::jsonb END
            WHERE conversation_id = ?
            """, id);
        db.update("UPDATE conversations SET title = '', deleted_at = now() WHERE id = ?", id);
    }

    private static ContractException notFound() {
        return error(ErrorCode.NOT_FOUND, "Диалог не найден. Проверьте /conversations.");
    }

    @Override
    public Page<Conversation> list(UUID ownerId, PageRequest page) {
        return window(db.query("""
            SELECT * FROM conversations WHERE owner_id = ? AND deleted_at IS NULL
            ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?
            """, CONVERSATION, ownerId, page.getLimit() + 1, page.getOffset()), page);
    }

    @Override
    public Page<StoredMessage> history(UUID ownerId, UUID conversationId, PageRequest page) {
        get(ownerId, conversationId);
        return window(db.query("""
            SELECT id, conversation_id, task_id, sequence, message_index, role, message->>'content' AS content, created_at
            FROM messages
            WHERE owner_id = ? AND conversation_id = ? AND jsonb_typeof(message->'content') = 'string'
              AND (role = 'USER' OR (role = 'ASSISTANT' AND COALESCE(message->'toolCalls', '[]'::jsonb) = '[]'::jsonb))
            ORDER BY sequence LIMIT ? OFFSET ?
            """, (rs, row) -> new StoredMessage(rs.getObject("id", UUID.class),
                rs.getObject("conversation_id", UUID.class), rs.getObject("task_id", UUID.class),
                rs.getLong("sequence"), rs.getInt("message_index"),
                new Message(Role.valueOf(rs.getString("role")), rs.getString("content"), List.of(), null),
                rs.getObject("created_at", OffsetDateTime.class).toInstant()),
            ownerId, conversationId, page.getLimit() + 1, page.getOffset()), page);
    }

    private static <T> Page<T> window(List<T> rows, PageRequest page) {
        int size = Math.min(rows.size(), page.getLimit());
        return new Page<>(rows.subList(0, size), page.getOffset(), rows.size() > size);
    }

    private static ContractException error(ErrorCode code, String message) {
        return new ContractException(new ErrorInfo(code, message, false));
    }
}
