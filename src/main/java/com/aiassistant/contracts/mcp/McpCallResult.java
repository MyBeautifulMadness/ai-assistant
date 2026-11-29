package com.aiassistant.contracts.mcp;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Objects;

public final class McpCallResult {
    private final JsonNode content;
    private final JsonNode structuredContent;
    private final boolean isError;

    @JsonCreator
    public McpCallResult(@JsonProperty("content") JsonNode content,
            @JsonProperty("structuredContent") JsonNode structuredContent,
            @JsonProperty("isError") boolean isError) {
        this.content = Objects.requireNonNull(content, "content").deepCopy();
        this.structuredContent = structuredContent == null ? null : structuredContent.deepCopy();
        this.isError = isError;
    }

    public JsonNode getContent() {
        return content == null ? null : content.deepCopy();
    }

    public JsonNode getStructuredContent() {
        return structuredContent == null ? null : structuredContent.deepCopy();
    }

    public boolean isIsError() {
        return isError;
    }
}
