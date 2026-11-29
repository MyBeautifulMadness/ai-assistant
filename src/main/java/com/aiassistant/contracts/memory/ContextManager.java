package com.aiassistant.contracts.memory;

import com.aiassistant.contracts.agent.AgentRequest;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.Message;

public interface ContextManager {
    void begin(AgentRequest request);
    void append(Message message, int messageIndex, ExecutionContext context);
    PreparedContext prepare(ContextRequest request, ExecutionContext context);
}
