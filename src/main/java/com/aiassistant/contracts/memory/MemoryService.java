package com.aiassistant.contracts.memory;

import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.common.Page;
import com.aiassistant.contracts.common.PageRequest;
import com.aiassistant.contracts.llm.Message;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface MemoryService {
    record Fact(long number, String text, String project) {
        public Fact(long number, String text) {
            this(number, text, "");
        }
    }

    StoredMessage append(Message message, ExecutionContext context, int messageIndex);
    List<StoredMessage> loadHistory(ExecutionContext context, long afterSequence);
    Optional<ContextSummary> loadSummary(ExecutionContext context);
    void saveSummary(ContextSummary summary, ExecutionContext context);
    default MemoryEntry remember(String text, ExecutionContext context) {
        return remember(text, null, null, context);
    }
    MemoryEntry remember(String text, String key, String previousText, ExecutionContext context);
    Page<Fact> facts(UUID owner, PageRequest page);
    Fact fact(UUID owner, long number);
    void forget(UUID owner, long number);
    List<MemoryHit> retrieve(MemoryQuery query, ExecutionContext context);
}
