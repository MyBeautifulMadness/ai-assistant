package com.aiassistant.mcp;

import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.mcp.McpClient;
import com.aiassistant.contracts.mcp.McpToolDefinition;
import com.aiassistant.contracts.tool.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import java.nio.charset.StandardCharsets;

final class McpToolAdapter implements Tool {
    private static final int LIMIT = 16 * 1024;
    private final McpClient client;
    private final String remoteName;
    private final ToolDefinition definition;

    McpToolAdapter(McpClient client, String name, McpToolDefinition remote) {
        this.client = client;
        remoteName = remote.getName();
        String description = remote.getDescription() == null ? remoteName : remote.getDescription();
        definition = new ToolDefinition(name, description, remote.getInputSchema());
    }

    @Override
    public ToolDefinition definition() { return definition; }

    @Override
    public ToolResult execute(JsonNode arguments, ToolExecutionContext context) {
        var result = client.callTool(remoteName, arguments, context);
        var data = JsonNodeFactory.instance.objectNode();
        var content = data.putArray("content");
        boolean truncated = false;
        int remaining = LIMIT - 128; // Reserve room for object keys, separators and omission flags.
        for (var block : result.getContent()) {
            var item = JsonNodeFactory.instance.objectNode();
            String type = block.path("type").asText();
            if ("text".equals(type)) {
                item.put("type", "text").put("text", block.path("text").asText());
            } else {
                item.put("type", type.length() <= 64 ? type : "unknown").put("omitted", true);
                truncated = true;
            }
            int size = size(item) + 1;
            if (size > remaining) {
                truncated = true;
                data.put("remainingContentOmitted", true);
                break;
            }
            content.add(item);
            remaining -= size;
        }
        var structured = result.getStructuredContent();
        if (structured != null && size(structured) <= remaining) data.set("structuredContent", structured);
        else if (structured != null) {
            data.put("structuredContentOmitted", true);
            truncated = true;
        }
        if (result.isIsError()) {
            return new ToolResult(ToolStatus.ERROR, data, new ErrorInfo(ErrorCode.TOOL_FAILED, "MCP tool reported an error", false), truncated);
        }
        return new ToolResult(ToolStatus.SUCCESS, data, null, truncated);
    }

    private static int size(JsonNode value) {
        return value.toString().getBytes(StandardCharsets.UTF_8).length;
    }
}
