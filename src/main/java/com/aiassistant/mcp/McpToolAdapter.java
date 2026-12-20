package com.aiassistant.mcp;

import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.mcp.McpClient;
import com.aiassistant.contracts.mcp.McpToolDefinition;
import com.aiassistant.contracts.tool.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;

final class McpToolAdapter implements Tool {
    private static final int LIMIT = 16 * 1024;
    private static final ObjectReader JSON = new ObjectMapper().reader()
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private final McpClient client;
    private final String remoteName;
    private final ToolDefinition definition;

    McpToolAdapter(McpClient client, String name, McpToolDefinition remote) {
        this.client = client;
        remoteName = remote.getName();
        String description = remote.getDescription() == null ? remoteName : remote.getDescription();
        var schema = remote.getInputSchema();
        // GitHub's HTTP transport annotation is irrelevant to stdio and is not a validation rule.
        for (var property : schema.path("properties")) {
            if (property instanceof ObjectNode object) object.remove("x-mcp-header");
        }
        definition = new ToolDefinition(name, description, schema);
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
                if (!result.isIsError() && "text".equals(type)) {
                    var summary = githubSummary(item.path("text").asText());
                    if (summary != null) {
                        item.put("text", summary.toString());
                        int summarySize = size(item) + 1;
                        if (summarySize <= remaining) {
                            content.add(item);
                            remaining -= summarySize;
                        }
                    }
                }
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

    // GitHub returns a single JSON text block. Large release assets or commit metadata
    // should not displace the identifiers and links the user asked for.
    private JsonNode githubSummary(String text) {
        if (!definition.getName().equals("mcp_github_" + remoteName)) return null;
        try {
            JsonNode source = JSON.readTree(text);
            if (remoteName.equals("get_latest_release") && source instanceof ObjectNode release
                    && release.path("tag_name").isTextual()) {
                return release.retain("tag_name", "name", "published_at", "html_url", "prerelease", "draft");
            }
            if (source.isArray() && (remoteName.equals("list_commits") || remoteName.equals("list_branches"))) {
                var rows = JsonNodeFactory.instance.arrayNode();
                for (var entry : source) {
                    if (!(entry instanceof ObjectNode row) || rows.size() >= 20) break;
                    if (remoteName.equals("list_commits")) {
                        rows.add(row.retain("sha", "html_url"));
                    } else {
                        rows.add(row.retain("name", "protected", "commit"));
                    }
                }
                if (!rows.isEmpty()) return rows;
            }
        } catch (JsonProcessingException ignored) {
            // A non-JSON result still follows the standard output limit.
        }
        return null;
    }

    private static int size(JsonNode value) {
        return value.toString().getBytes(StandardCharsets.UTF_8).length;
    }
}
