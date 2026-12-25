package com.aiassistant.contracts.memory;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Objects;
import com.aiassistant.contracts.llm.Message;
import com.aiassistant.contracts.tool.ToolDefinition;

public final class PreparedContext {
    private final List<Message> messages;
    private final int estimatedInputTokens;
    private final boolean compacted;
    private final ContextBreakdown breakdown;
    private final List<ToolDefinition> tools;

    @JsonCreator
    public PreparedContext(@JsonProperty("messages") List<Message> messages,
            @JsonProperty("estimatedInputTokens") int estimatedInputTokens,
            @JsonProperty("compacted") boolean compacted) {
        this(messages, estimatedInputTokens, compacted, null, null);
    }

    public PreparedContext(List<Message> messages, ContextBreakdown breakdown, List<ToolDefinition> tools) {
        this(messages, breakdown.estimatedInput(), breakdown.compactionRounds() > 0, breakdown, List.copyOf(tools));
    }

    private PreparedContext(List<Message> messages, int estimatedInputTokens, boolean compacted,
            ContextBreakdown breakdown, List<ToolDefinition> tools) {
        this.breakdown = breakdown;
        this.tools = tools;
        this.messages = List.copyOf(Objects.requireNonNull(messages, "messages"));
        this.estimatedInputTokens = estimatedInputTokens;
        this.compacted = compacted;
    }

    public List<Message> getMessages() {
        return messages;
    }

    public int getEstimatedInputTokens() {
        return estimatedInputTokens;
    }

    public boolean isCompacted() {
        return compacted;
    }

    public ContextBreakdown breakdown() {
        return breakdown;
    }

    public List<ToolDefinition> toolsOr(List<ToolDefinition> fallback) {
        return tools == null ? fallback : tools;
    }
}
