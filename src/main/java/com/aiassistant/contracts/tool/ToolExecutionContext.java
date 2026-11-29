package com.aiassistant.contracts.tool;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Objects;
import java.util.UUID;
import com.aiassistant.contracts.common.ExecutionContext;

public final class ToolExecutionContext {
    private final ExecutionContext execution;
    private final String toolCallId;
    private final UUID toolInvocationId;

    @JsonCreator
    public ToolExecutionContext(@JsonProperty("execution") ExecutionContext execution,
            @JsonProperty("toolCallId") String toolCallId,
            @JsonProperty("toolInvocationId") UUID toolInvocationId) {
        this.execution = Objects.requireNonNull(execution, "execution");
        this.toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
        this.toolInvocationId = Objects.requireNonNull(toolInvocationId, "toolInvocationId");
    }

    public ExecutionContext getExecution() {
        return execution;
    }

    public String getToolCallId() {
        return toolCallId;
    }

    public UUID getToolInvocationId() {
        return toolInvocationId;
    }
}
