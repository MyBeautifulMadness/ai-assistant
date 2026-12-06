package com.aiassistant.memory;

import com.aiassistant.contracts.common.*;
import com.aiassistant.contracts.llm.*;
import com.aiassistant.contracts.memory.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class JdbcMemoryService implements MemoryService {
    private final JdbcMessageHistory history;
    private final JdbcTemplate db;
    private final LlmClient llm;
    private final String embeddingModel;

    public JdbcMemoryService(JdbcMessageHistory history, JdbcTemplate db, LlmClient llm,
            @Value("${assistant.llm.embedding-model}") String embeddingModel,
            @Value("${assistant.llm.embedding-dimensions}") int dimensions) {
        if (embeddingModel.isBlank() || dimensions != 1536) {
            throw new IllegalArgumentException("Memory requires a configured embedding model and vector(1536)");
        }
        this.history = history;
        this.db = db;
        this.llm = llm;
        this.embeddingModel = embeddingModel;
    }

    @Override
    public MemoryEntry remember(String text, ExecutionContext context) {
        var vector = embed(text, context);
        return db.queryForObject("""
            INSERT INTO memory_entries (id, owner_id, source_conversation_id, source_task_id, text, embedding_model, embedding)
            VALUES (?, ?, ?, ?, ?, ?, CAST(? AS vector))
            RETURNING id, owner_id, source_conversation_id, source_task_id, text, created_at
            """, (rs, row) -> entry(rs), UUID.randomUUID(), context.getOwnerId(), context.getConversationId(),
            context.getTaskId(), text, vector.model(), vector.literal());
    }

    @Override
    public List<MemoryHit> retrieve(MemoryQuery query, ExecutionContext context) {
        var vector = embed(query.getText(), context);
        String sql = """
            SELECT id, owner_id, source_conversation_id, source_task_id, text, created_at,
                   1 - (embedding <=> CAST(? AS vector)) AS score
            FROM memory_entries WHERE owner_id = ? AND embedding_model = ?
            """;
        var args = new java.util.ArrayList<Object>(List.of(vector.literal(), context.getOwnerId(), vector.model()));
        if (query.getScope() == MemoryScope.CONVERSATION) {
            sql += " AND source_conversation_id = ?";
            args.add(context.getConversationId());
        }
        args.add(query.getLimit());
        return db.query(sql + " ORDER BY score DESC, id LIMIT ?", (rs, row) -> new MemoryHit(entry(rs),
            rs.getDouble("score")), args.toArray());
    }

    private record Vector(String model, String literal) {}

    private Vector embed(String text, ExecutionContext context) {
        if (text == null || text.isBlank() || text.indexOf(0) >= 0) {
            throw new ContractException(new ErrorInfo(ErrorCode.INVALID_ARGUMENT, "Memory requires nonblank text without NUL", false));
        }
        history.requireTask(context);
        var response = llm.embed(new EmbeddingRequest(embeddingModel, List.of(text)), context);
        if (response.getModel().isBlank() || response.getVectors().size() != 1 || response.getVectors().getFirst().size() != 1536) {
            throw invalidVector();
        }
        // pgvector stores float32 coordinates; cosine distance is undefined for a zero vector.
        var values = new java.util.StringJoiner(",", "[", "]");
        boolean nonzero = false;
        for (double coordinate : response.getVectors().getFirst()) {
            float value = (float) coordinate;
            if (!Float.isFinite(value)) throw invalidVector();
            nonzero |= value != 0;
            values.add(Float.toString(value));
        }
        if (!nonzero) throw invalidVector();
        return new Vector(response.getModel(), values.toString());
    }

    private static ContractException invalidVector() {
        return new ContractException(new ErrorInfo(ErrorCode.LLM_PROTOCOL_ERROR, "Unusable memory embedding", false));
    }

    private static MemoryEntry entry(ResultSet rs) throws SQLException {
        return new MemoryEntry(rs.getObject("id", UUID.class), rs.getObject("owner_id", UUID.class),
            rs.getObject("source_conversation_id", UUID.class), rs.getObject("source_task_id", UUID.class),
            rs.getString("text"), rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }

    @Override
    public StoredMessage append(Message message, ExecutionContext context, int index) {
        return history.append(message, context, index);
    }

    @Override
    public List<StoredMessage> loadHistory(ExecutionContext context, long afterSequence) {
        return history.loadHistory(context, afterSequence);
    }

    @Override
    public Optional<ContextSummary> loadSummary(ExecutionContext context) {
        return history.loadSummary(context);
    }

    @Override
    public void saveSummary(ContextSummary summary, ExecutionContext context) {
        history.saveSummary(summary, context);
    }
}
