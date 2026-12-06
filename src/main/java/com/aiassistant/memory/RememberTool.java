package com.aiassistant.memory;

import com.aiassistant.contracts.memory.MemoryService;
import com.aiassistant.contracts.tool.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

@Component
class RememberTool implements Tool {
    private final MemoryService memory;
    private final ObjectMapper json;
    private final ToolDefinition definition;

    RememberTool(MemoryService memory, ObjectMapper json) {
        this.memory = memory;
        this.json = json;
        var schema = json.createObjectNode().put("type", "object").put("additionalProperties", false);
        schema.putArray("required").add("text");
        schema.putObject("properties").putObject("text").put("type", "string");
        definition = new ToolDefinition("remember", "Save a fact the user explicitly asks to remember.", schema);
    }

    @Override
    public ToolDefinition definition() {
        return definition;
    }

    @Override
    public ToolResult execute(JsonNode arguments, ToolExecutionContext context) {
        var entry = memory.remember(arguments.path("text").textValue(), context.getExecution());
        return new ToolResult(ToolStatus.SUCCESS, json.createObjectNode().put("memoryId", entry.getId().toString()), null, false);
    }
}
