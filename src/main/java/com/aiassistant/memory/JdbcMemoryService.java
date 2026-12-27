package com.aiassistant.memory;

import com.aiassistant.contracts.common.*;
import com.aiassistant.contracts.llm.*;
import com.aiassistant.contracts.memory.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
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
    @Transactional
    public MemoryEntry remember(String text, String key, String previousText, ExecutionContext context) {
        validateText(text);
        text = text.strip();
        if (key != null) {
            key = key.strip().toLowerCase(Locale.ROOT);
            if (!key.matches("[a-z][a-z0-9_.-]{0,95}")) {
                throw new ContractException(new ErrorInfo(ErrorCode.INVALID_ARGUMENT, "Invalid memory key", false));
            }
        }
        if (previousText != null) validateText(previousText);
        String project = projectFor(context);
        var vector = embed(text, context);
        var owner = context.getOwnerId();
        // Serialize decisions across chats only after the external embedding request.
        db.queryForObject("SELECT id FROM owners WHERE id = ? FOR UPDATE", UUID.class, owner);
        record Match(UUID id, String text) {}
        var matches = db.query("""
            SELECT id, text FROM memory_entries WHERE owner_id = ? AND project_key = ? AND
              (fact_key = ? OR (text = ? AND (fact_key IS NULL OR CAST(? AS text) IS NULL)))
            ORDER BY fact_key NULLS LAST, memory_number LIMIT 2 FOR UPDATE
            """, (rs, row) -> new Match(rs.getObject(1, UUID.class), rs.getString(2)),
            owner, project, key, previousText == null ? text : previousText, key);
        if (previousText != null && (matches.size() != 1 || !previousText.equals(matches.getFirst().text()))) {
            throw new ContractException(new ErrorInfo(ErrorCode.CONFLICT, "Stored fact changed or ambiguous", false));
        }
        if (!matches.isEmpty()) {
            return db.queryForObject("""
                UPDATE memory_entries SET text = ?, fact_key = coalesce(?, fact_key), embedding_model = ?, embedding = CAST(? AS vector),
                    source_conversation_id = ?, source_task_id = ?
                WHERE owner_id = ? AND id = ?
                RETURNING id, owner_id, source_conversation_id, source_task_id, text, created_at, fact_key
                """, (rs, row) -> entry(rs), text, key, vector.model(), vector.literal(),
                context.getConversationId(), context.getTaskId(), owner, matches.getFirst().id());
        }
        return db.queryForObject("""
            INSERT INTO memory_entries (id, owner_id, source_conversation_id, source_task_id, text, embedding_model, embedding, fact_key, project_key)
            VALUES (?, ?, ?, ?, ?, ?, CAST(? AS vector), ?, ?)
            RETURNING id, owner_id, source_conversation_id, source_task_id, text, created_at, fact_key
            """, (rs, row) -> entry(rs), UUID.randomUUID(), owner, context.getConversationId(),
            context.getTaskId(), text, vector.model(), vector.literal(), key, project);
    }

    @Override
    public List<MemoryHit> retrieve(MemoryQuery query, ExecutionContext context) {
        validateText(query.getText());
        String project = projectFor(context);
        Vector vector;
        try {
            vector = embed(query.getText(), context);
        } catch (ContractException failure) {
            switch (failure.getError().getCode()) {
                case LLM_UNAVAILABLE, LLM_PROTOCOL_ERROR, RATE_LIMITED, CONTEXT_OVERFLOW -> vector = null;
                default -> throw failure;
            }
        }
        // Exact scan of a personal corpus. Combine cosine with the fraction of distinct query
        // lexemes found in the fact. Never compare vectors from different embedding models.
        String sql = """
            WITH q AS (
                SELECT tsvector_to_array(to_tsvector('pg_catalog.russian', ?)) AS words,
                       CAST(? AS text) AS model, CAST(? AS vector) AS embedding
            )
            SELECT m.id, owner_id, source_conversation_id, source_task_id, text, created_at, fact_key,
                   CASE WHEN embedding_model = q.model THEN greatest(0, 1 - (m.embedding <=> q.embedding)) ELSE 0 END
                   + (SELECT count(*) FROM unnest(q.words) w WHERE w = ANY(search_words))::float8
                     / greatest(1, cardinality(q.words)) AS score
            FROM memory_entries m CROSS JOIN q
            WHERE owner_id = ? AND project_key = ? AND (embedding_model = q.model OR search_words && q.words)
            """;
        var args = new java.util.ArrayList<Object>();
        args.add(query.getText());
        args.add(vector == null ? null : vector.model());
        args.add(vector == null ? null : vector.literal());
        args.add(context.getOwnerId());
        args.add(project);
        if (query.getScope() == MemoryScope.CONVERSATION) {
            sql += " AND source_conversation_id = ?";
            args.add(context.getConversationId());
        }
        args.add(query.getLimit());
        return db.query(sql + " ORDER BY score DESC, memory_number DESC LIMIT ?", (rs, row) -> new MemoryHit(entry(rs),
            rs.getDouble("score")), args.toArray());
    }

    private String projectFor(ExecutionContext context) {
        history.requireTask(context);
        return db.queryForObject("SELECT project_key FROM conversations WHERE id = ? AND owner_id = ?",
            String.class, context.getConversationId(), context.getOwnerId());
    }

    @Override
    public Page<Fact> facts(UUID owner, PageRequest page) {
        var rows = db.query("""
            SELECT memory_number, text, project_key FROM memory_entries WHERE owner_id = ?
            ORDER BY memory_number DESC LIMIT ? OFFSET ?
            """, (rs, row) -> new Fact(rs.getLong(1), rs.getString(2), rs.getString(3)), owner, page.getLimit() + 1, page.getOffset());
        boolean more = rows.size() > page.getLimit();
        return new Page<>(more ? rows.subList(0, page.getLimit()) : rows, page.getOffset(), more);
    }

    @Override
    public Fact fact(UUID owner, long number) {
        return db.query("SELECT text, project_key FROM memory_entries WHERE owner_id = ? AND memory_number = ?",
            (rs, row) -> new Fact(number, rs.getString(1), rs.getString(2)), owner, number)
            .stream().findFirst().orElseThrow(JdbcMemoryService::notFound);
    }

    @Override
    public void forget(UUID owner, long number) {
        if (db.update("DELETE FROM memory_entries WHERE owner_id = ? AND memory_number = ?", owner, number) == 0) {
            throw notFound();
        }
    }

    private static ContractException notFound() {
        return new ContractException(new ErrorInfo(ErrorCode.NOT_FOUND, "Факт не найден. Проверьте /memory.", false));
    }

    private record Vector(String model, String literal) {}

    private static void validateText(String text) {
        if (text == null || text.isBlank() || text.indexOf(0) >= 0) {
            throw new ContractException(new ErrorInfo(ErrorCode.INVALID_ARGUMENT, "Memory requires nonblank text without NUL", false));
        }
    }

    private Vector embed(String text, ExecutionContext context) {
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
            rs.getString("text"), rs.getObject("created_at", OffsetDateTime.class).toInstant(), rs.getString("fact_key"));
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
