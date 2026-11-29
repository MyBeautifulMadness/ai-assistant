package com.aiassistant.contracts.system;

import com.aiassistant.contracts.common.ExecutionContext;

public interface SandboxExecutor {
    ExecutionResult execute(ExecutionRequest request, ExecutionContext context);
}
