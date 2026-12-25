package com.aiassistant.memory;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.Message;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.contracts.memory.ContextSummary;
import com.aiassistant.contracts.memory.StoredMessage;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Repository
public class JdbcMessageHistory {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final RowMapper<StoredMessage> mapper;

    public JdbcMessageHistory(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
        this.mapper = (rs, row) -> {
            try {
                var node = json.readTree(rs.getString("message"));
                // Earlier text-only history entries can omit the empty tool call list.
                if (node.isObject() && !node.has("toolCalls")) {
                    ((com.fasterxml.jackson.databind.node.ObjectNode) node).putArray("toolCalls");
                }
                return new StoredMessage(rs.getObject("id", UUID.class), rs.getObject("conversation_id", UUID.class),
                    rs.getObject("task_id", UUID.class), rs.getLong("sequence"), rs.getInt("message_index"),
                    json.treeToValue(node, Message.class), rs.getObject("created_at", OffsetDateTime.class).toInstant());
            } catch (JsonProcessingException e) {
                throw error(ErrorCode.INTERNAL_ERROR, "Invalid stored message");
            }
        };
    }

    @Transactional
    public StoredMessage append(Message message, ExecutionContext context, int messageIndex) {
        if (message == null || messageIndex < 0 || message.getRole() == Role.SYSTEM
                || (messageIndex == 0) != (message.getRole() == Role.USER)) {
            throw error(ErrorCode.INVALID_ARGUMENT, "Invalid message role or index");
        }
        long sequence = conversationSequence(context, true);
        var previous = db.query("SELECT * FROM messages WHERE task_id = ? AND message_index = ?", mapper,
            context.getTaskId(), messageIndex);
        if (!previous.isEmpty()) {
            var stored = previous.getFirst();
            if (!json.valueToTree(stored.getMessage()).equals(json.valueToTree(message))) {
                throw error(ErrorCode.CONFLICT, "Different message already stored at this index");
            }
            return stored;
        }
        String payload;
        try {
            payload = json.writeValueAsString(message);
        } catch (JsonProcessingException e) {
            throw error(ErrorCode.INVALID_ARGUMENT, "Message cannot be serialized");
        }
        var stored = db.queryForObject("""
            INSERT INTO messages (id, owner_id, conversation_id, task_id, sequence, message_index, role, message)
            VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb)) RETURNING *
            """, mapper, UUID.randomUUID(), context.getOwnerId(), context.getConversationId(), context.getTaskId(),
            sequence, messageIndex, message.getRole().name(), payload);
        db.update("UPDATE conversations SET next_sequence = next_sequence + 1 WHERE id = ?", context.getConversationId());
        if (context.workload() == ExecutionContext.Workload.BACKGROUND && message.getRole() == Role.TOOL) {
            // Atomically publish the result and clear the guard. On an uncertain side effect
            // the guard remains in PostgreSQL and automatic recovery refuses to replay it.
            if (db.update("""
                    UPDATE tasks SET pending_tool_index = NULL WHERE id = ? AND source = 'BACKGROUND'
                    AND status = 'RUNNING' AND deadline = ? AND pending_tool_index = ?
                    """, context.getTaskId(), java.sql.Timestamp.from(context.getDeadline()), messageIndex) != 1) {
                throw error(ErrorCode.CONFLICT, "Tool result no longer belongs to this task attempt");
            }
        }
        return stored;
    }

    public List<StoredMessage> taskHistory(ExecutionContext context) {
        long next = conversationSequence(context, false);
        var rows = db.query("""
                SELECT * FROM messages WHERE owner_id = ? AND conversation_id = ? AND task_id = ? ORDER BY message_index
                """, mapper, context.getOwnerId(), context.getConversationId(), context.getTaskId());
        if (!rows.isEmpty() && rows.getLast().getSequence() + 1 != next) {
            throw error(ErrorCode.CONFLICT, "В диалоге появились другие сообщения. Проверьте фоновую задачу.");
        }
        return rows;
    }

    public List<StoredMessage> loadHistory(ExecutionContext context, long afterSequence) {
        if (afterSequence < 0) {
            throw error(ErrorCode.INVALID_ARGUMENT, "History cursor must be nonnegative");
        }
        conversationSequence(context, false);
        return db.query("""
            SELECT * FROM messages WHERE owner_id = ? AND conversation_id = ? AND sequence > ? ORDER BY sequence
            """, mapper, context.getOwnerId(), context.getConversationId(), afterSequence);
    }

    public String toolOutput(ExecutionContext context, long sequence) {
        return db.queryForList("""
                SELECT m.message->>'content'
                FROM messages m JOIN conversations c ON c.id = m.conversation_id AND c.owner_id = m.owner_id
                JOIN tasks t ON t.conversation_id = c.id AND t.owner_id = c.owner_id
                WHERE t.id = ? AND c.id = ? AND c.workspace_id = ? AND c.owner_id = ?
                    AND c.deleted_at IS NULL AND m.role = 'TOOL' AND m.sequence = ?
                """, String.class, context.getTaskId(), context.getConversationId(), context.getWorkspaceId(),
                context.getOwnerId(), sequence).stream().findFirst()
                .orElseThrow(() -> error(ErrorCode.NOT_FOUND, "Tool result not found in this conversation"));
    }

    public java.util.Optional<ContextSummary> loadSummary(ExecutionContext context) {
        conversationSequence(context, false);
        return db.query("""
            SELECT text, through_sequence, created_at FROM context_summaries
            WHERE conversation_id = ? AND owner_id = ?
            """, (rs, row) -> new ContextSummary(rs.getString("text"), rs.getLong("through_sequence"),
            rs.getObject("created_at", OffsetDateTime.class).toInstant()), context.getConversationId(),
            context.getOwnerId()).stream().findFirst();
    }

    @Transactional
    public void saveSummary(ContextSummary summary, ExecutionContext context) {
        conversationSequence(context, true);
        db.update("""
            INSERT INTO context_summaries (conversation_id, owner_id, through_sequence, text)
            VALUES (?, ?, ?, ?) ON CONFLICT (conversation_id) DO UPDATE
            SET through_sequence = EXCLUDED.through_sequence, text = EXCLUDED.text, created_at = now()
            WHERE context_summaries.through_sequence < EXCLUDED.through_sequence
            """, context.getConversationId(), context.getOwnerId(), summary.getThroughSequence(), summary.getText());
    }
    void requireTask(ExecutionContext context) {
        conversationSequence(context, false);
    }

    private long conversationSequence(ExecutionContext context, boolean lock) {
        String query = """
            SELECT c.next_sequence FROM conversations c JOIN tasks t ON t.conversation_id = c.id
            WHERE c.id = ? AND c.owner_id = ? AND c.workspace_id = ? AND t.id = ?
            """;
        return db.queryForList(lock ? query + " FOR UPDATE OF c" : query, Long.class, context.getConversationId(),
            context.getOwnerId(), context.getWorkspaceId(), context.getTaskId()).stream().findFirst()
            .orElseThrow(() -> error(ErrorCode.NOT_FOUND, "Task or conversation not found"));
    }

    private static ContractException error(ErrorCode code, String message) {
        return new ContractException(new ErrorInfo(code, message, false));
    }
}
