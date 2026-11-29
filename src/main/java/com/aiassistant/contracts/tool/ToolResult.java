package com.aiassistant.contracts.tool;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Objects;
import com.aiassistant.contracts.common.ErrorInfo;

public final class ToolResult {
    private final ToolStatus status;
    private final JsonNode data;
    private final ErrorInfo error;
    private final boolean truncated;

    @JsonCreator
    public ToolResult(@JsonProperty("status") ToolStatus status,
            @JsonProperty("data") JsonNode data,
            @JsonProperty("error") ErrorInfo error,
            @JsonProperty("truncated") boolean truncated) {
        this.status = Objects.requireNonNull(status, "status");
        this.data = data == null ? null : data.deepCopy();
        this.error = error;
        this.truncated = truncated;
        if (status == ToolStatus.SUCCESS && (error != null || data == null) || status == ToolStatus.ERROR && error == null) throw new IllegalArgumentException("Invalid tool result");
    }

    public ToolStatus getStatus() {
        return status;
    }

    public JsonNode getData() {
        return data == null ? null : data.deepCopy();
    }

    public ErrorInfo getError() {
        return error;
    }

    public boolean isTruncated() {
        return truncated;
    }
}
