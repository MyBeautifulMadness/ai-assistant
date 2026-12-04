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

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Service
class JdbcConversationService implements ConversationService {
    private static final RowMapper<Conversation> CONVERSATION = (rs, row) -> new Conversation(
        rs.getObject("id", UUID.class), rs.getObject("owner_id", UUID.class), rs.getString("title"),
        rs.getObject("created_at", OffsetDateTime.class).toInstant());

    private final JdbcTemplate db;
    private final OwnerIdentity owner;

    JdbcConversationService(JdbcTemplate db, OwnerIdentity owner) {
        this.db = db;
        this.owner = owner;
    }

    @Override
    public Conversation create(UUID ownerId, String title) {
        if (title == null || title.isBlank() || title.length() > 200 || title.indexOf(0) >= 0) {
            throw error(ErrorCode.INVALID_ARGUMENT, "Conversation title must contain 1 to 200 characters");
        }
        UUID workspace = owner.workspaceFor(ownerId)
            .orElseThrow(() -> error(ErrorCode.NOT_FOUND, "Workspace not found"));
        return db.queryForObject("""
            INSERT INTO conversations (id, owner_id, workspace_id, title) VALUES (?, ?, ?, ?)
            RETURNING id, owner_id, title, created_at
            """, CONVERSATION, UUID.randomUUID(), ownerId, workspace, title.strip());
    }

    @Override
    public Conversation get(UUID ownerId, UUID conversationId) {
        return db.query("""
            SELECT id, owner_id, title, created_at FROM conversations WHERE owner_id = ? AND id = ?
            """, CONVERSATION, ownerId, conversationId).stream().findFirst()
            .orElseThrow(() -> error(ErrorCode.NOT_FOUND, "Conversation not found"));
    }

    @Override
    public Page<Conversation> list(UUID ownerId, PageRequest page) {
        return window(db.query("""
            SELECT id, owner_id, title, created_at FROM conversations WHERE owner_id = ?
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
