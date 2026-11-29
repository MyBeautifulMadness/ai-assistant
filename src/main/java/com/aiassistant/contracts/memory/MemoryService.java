package com.aiassistant.contracts.memory;

import java.util.List;
import java.util.Optional;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.Message;

public interface MemoryService {
    StoredMessage append(Message message, ExecutionContext context, int messageIndex);
    List<StoredMessage> loadHistory(ExecutionContext context, long afterSequence);
    Optional<ContextSummary> loadSummary(ExecutionContext context);
    void saveSummary(ContextSummary summary, ExecutionContext context);
    MemoryEntry remember(String text, ExecutionContext context);
    List<MemoryHit> retrieve(MemoryQuery query, ExecutionContext context);
}
