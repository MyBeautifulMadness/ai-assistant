package com.aiassistant.context;

import com.aiassistant.contracts.tool.Tool;
import com.aiassistant.contracts.tool.ToolDefinition;
import com.aiassistant.contracts.tool.ToolExecutionContext;
import com.aiassistant.contracts.tool.ToolResult;
import com.aiassistant.memory.JdbcMessageHistory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

@Component
final class ReadToolResult implements Tool {
    static final String NAME = "read_tool_result";
    private final ToolDefinition definition;
    private final JdbcMessageHistory history;
    private final ToolResultLimiter limiter;

    ReadToolResult(ObjectMapper json, JdbcMessageHistory history, ToolResultLimiter limiter) {
        this.history = history;
        this.limiter = limiter;
        var schema = json.createObjectNode().put("type", "object").put("additionalProperties", false);
        schema.putArray("required").add("result");
        var fields = schema.putObject("properties");
        fields.putObject("result").put("type", "integer").put("minimum", 1).put("maximum", Long.MAX_VALUE);
        fields.putObject("offset").put("type", "integer").put("minimum", 0).put("maximum", Integer.MAX_VALUE);
        fields.putObject("find").put("type", "string");
        definition = new ToolDefinition(NAME,
                "For a truncated tool output, use data.result to read its saved JSON without rerunning the tool. "
                + "Use find for exact text (up to 256 characters) or offset (Unicode, default 0). "
                + "Continue at nextOffset. Check omitted details before acting. sourceTruncated means upstream data was already incomplete.",
                schema);
    }

    @Override
    public ToolDefinition definition() {
        return definition;
    }

    @Override
    public ToolResult execute(JsonNode arguments, ToolExecutionContext context) {
        long sequence = arguments.get("result").longValue();
        String output = history.toolOutput(context.getExecution(), sequence);
        return limiter.page(output, sequence, arguments.path("offset").asInt(0),
                arguments.path("find").asText(""), context.getToolCallId());
    }
}
