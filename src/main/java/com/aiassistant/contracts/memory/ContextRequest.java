package com.aiassistant.contracts.memory;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Objects;
import com.aiassistant.contracts.tool.ToolDefinition;

public final class ContextRequest {
    private final String model;
    private final List<ToolDefinition> tools;
    private final int windowTokens;
    private final int reservedOutputTokens;

    @JsonCreator
    public ContextRequest(@JsonProperty("model") String model,
            @JsonProperty("tools") List<ToolDefinition> tools,
            @JsonProperty("windowTokens") int windowTokens,
            @JsonProperty("reservedOutputTokens") int reservedOutputTokens) {
        this.model = Objects.requireNonNull(model, "model");
        this.tools = List.copyOf(Objects.requireNonNull(tools, "tools"));
        this.windowTokens = windowTokens;
        this.reservedOutputTokens = reservedOutputTokens;
        if (reservedOutputTokens < 1 || windowTokens <= reservedOutputTokens) throw new IllegalArgumentException("Invalid token window");
    }

    public String getModel() {
        return model;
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
