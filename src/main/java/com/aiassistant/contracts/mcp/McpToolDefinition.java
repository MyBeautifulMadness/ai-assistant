package com.aiassistant.contracts.mcp;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Objects;

public final class McpToolDefinition {
    private final String name;
    private final String description;
    private final JsonNode inputSchema;

    @JsonCreator
    public McpToolDefinition(@JsonProperty("name") String name,
            @JsonProperty("description") String description,
            @JsonProperty("inputSchema") JsonNode inputSchema) {
        this.name = Objects.requireNonNull(name, "name");
        this.description = description;
        this.inputSchema = Objects.requireNonNull(inputSchema, "inputSchema").deepCopy();
    }

    public String getName() {
        return name;
    }

    public String getDescription() {
        return description;
    }

    public JsonNode getInputSchema() {
        return inputSchema == null ? null : inputSchema.deepCopy();
    }
}
