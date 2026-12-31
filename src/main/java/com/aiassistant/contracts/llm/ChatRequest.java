package com.aiassistant.contracts.llm;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Objects;
import com.aiassistant.contracts.tool.ToolDefinition;
import com.aiassistant.contracts.memory.ContextBreakdown;

public final class ChatRequest {
    public enum Purpose {
        ARCHITECTURE, REVIEW, COMPLEX_LOGIC, DIAGNOSIS, ANALYSIS, PLAN_REVIEW_SOL, PLAN_REVIEW_ASTRA, PLAN_REVISION_SOL, PLAN_REVISION_ASTRA, DEVELOPMENT, EXTRACTION, GENERAL, COMPACTION, BACKLOG
    }

    private final Purpose purpose;
    private final ContextBreakdown breakdown;
    private final String model;
    private final List<Message> messages;
    private final List<ToolDefinition> tools;
    private final int maxOutputTokens;

    @JsonCreator
    public ChatRequest(@JsonProperty("model") String model,
            @JsonProperty("messages") List<Message> messages,
            @JsonProperty("tools") List<ToolDefinition> tools,
            @JsonProperty("maxOutputTokens") int maxOutputTokens) {
        this(model, messages, tools, maxOutputTokens, Purpose.GENERAL);
    }

    public ChatRequest(String model, List<Message> messages, List<ToolDefinition> tools, int maxOutputTokens,
            Purpose purpose) {
        this(model, messages, tools, maxOutputTokens, purpose, null);
    }

    public ChatRequest(String model, List<Message> messages, List<ToolDefinition> tools, int maxOutputTokens,
            Purpose purpose, ContextBreakdown breakdown) {
        this.breakdown = breakdown;
        this.purpose = Objects.requireNonNull(purpose, "purpose");
        this.model = Objects.requireNonNull(model, "model");
        this.messages = List.copyOf(Objects.requireNonNull(messages, "messages"));
        this.tools = List.copyOf(Objects.requireNonNull(tools, "tools"));
        this.maxOutputTokens = maxOutputTokens;
        if (maxOutputTokens < 1) throw new IllegalArgumentException("Invalid output limit");
    }

    public String getModel() {
        return model;
    }

    public Purpose purpose() {
        return purpose;
    }

    public ContextBreakdown breakdown() {
        return breakdown;
    }

    public List<Message> getMessages() {
        return messages;
    }

    public List<ToolDefinition> getTools() {
        return tools;
    }

    public int getMaxOutputTokens() {
        return maxOutputTokens;
    }
}
