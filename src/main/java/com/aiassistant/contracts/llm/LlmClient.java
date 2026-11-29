package com.aiassistant.contracts.llm;

import com.aiassistant.contracts.common.ExecutionContext;

public interface LlmClient {
    ChatResponse chat(ChatRequest request, ExecutionContext context);
    EmbeddingResponse embed(EmbeddingRequest request, ExecutionContext context);
}
