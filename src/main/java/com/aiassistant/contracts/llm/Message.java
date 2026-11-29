package com.aiassistant.contracts.llm;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Objects;

public final class Message {
    private final Role role;
    private final String content;
    private final List<ToolCall> toolCalls;
    private final String toolCallId;

    @JsonCreator
    public Message(@JsonProperty("role") Role role,
            @JsonProperty("content") String content,
            @JsonProperty("toolCalls") List<ToolCall> toolCalls,
            @JsonProperty("toolCallId") String toolCallId) {
        this.role = Objects.requireNonNull(role, "role");
        this.content = content;
        this.toolCalls = List.copyOf(Objects.requireNonNull(toolCalls, "toolCalls"));
        this.toolCallId = toolCallId;
        if (role == Role.TOOL && (content == null || toolCallId == null || !toolCalls.isEmpty())) throw new IllegalArgumentException("Invalid TOOL message");
        if (role != Role.TOOL && toolCallId != null) throw new IllegalArgumentException("Unexpected toolCallId");
        if ((role == Role.USER || role == Role.SYSTEM) && (content == null || !toolCalls.isEmpty())) throw new IllegalArgumentException("Invalid message");
        if (role == Role.ASSISTANT && content == null && toolCalls.isEmpty()) throw new IllegalArgumentException("Empty assistant message");
        if (toolCalls.stream().map(ToolCall::getId).distinct().count() != toolCalls.size()) throw new IllegalArgumentException("Duplicate tool call ID");
    }

    public Role getRole() {
        return role;
    }

    public String getContent() {
        return content;
    }

    public List<ToolCall> getToolCalls() {
        return toolCalls;
    }

    public String getToolCallId() {
        return toolCallId;
    }
}
