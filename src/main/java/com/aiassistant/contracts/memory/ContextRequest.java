package com.aiassistant.contracts.memory;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Objects;
import com.aiassistant.contracts.tool.ToolDefinition;
import com.aiassistant.contracts.llm.ChatRequest.Purpose;

public final class ContextRequest {
    private final String model;
    private final List<ToolDefinition> tools;
    private final int windowTokens;
    private final int reservedOutputTokens;
    private final Purpose purpose;

    @JsonCreator
    public ContextRequest(@JsonProperty("model") String model,
            @JsonProperty("tools") List<ToolDefinition> tools,
            @JsonProperty("windowTokens") int windowTokens,
            @JsonProperty("reservedOutputTokens") int reservedOutputTokens) {
        this(model, tools, windowTokens, reservedOutputTokens, Purpose.GENERAL);
    }

    public ContextRequest(String model, List<ToolDefinition> tools, int windowTokens, int reservedOutputTokens,
            Purpose purpose) {
        this.purpose = Objects.requireNonNull(purpose, "purpose");
        this.model = Objects.requireNonNull(model, "model");
        this.tools = List.copyOf(Objects.requireNonNull(tools, "tools"));
        this.windowTokens = windowTokens;
        this.reservedOutputTokens = reservedOutputTokens;
        if (reservedOutputTokens < 1 || windowTokens <= reservedOutputTokens) throw new IllegalArgumentException("Invalid token window");
    }

    public String getModel() {
        return model;
    }

    public Purpose purpose() {
        return purpose;
    }

    public List<ToolDefinition> getTools() {
        return tools;
    }

    public int getWindowTokens() {
        return windowTokens;
    }

    public int getReservedOutputTokens() {
        return reservedOutputTokens;
    }
}
