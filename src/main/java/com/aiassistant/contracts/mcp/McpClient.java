package com.aiassistant.contracts.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import com.aiassistant.contracts.tool.ToolExecutionContext;

public interface McpClient extends AutoCloseable {
    McpServerInfo initialize();
    List<McpToolDefinition> listTools();
    McpCallResult callTool(String remoteName, JsonNode arguments,
                           ToolExecutionContext context);
    @Override void close();
}
