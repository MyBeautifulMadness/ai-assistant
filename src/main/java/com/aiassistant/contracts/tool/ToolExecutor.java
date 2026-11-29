package com.aiassistant.contracts.tool;

import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.ToolCall;

public interface ToolExecutor {
    ToolResult execute(ToolCall call, ExecutionContext context);
}
