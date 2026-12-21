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
        var properties = schema.putObject("properties");
        properties.putObject("text").put("type", "string").put("description", "One complete, current fact.");
        properties.putObject("key").put("type", "string").put("description",
            "For a single-valued property, reuse its stable lowercase key (user.city, user.name, user.employer, "
            + "user.favorite_drink). Same key replaces the old value. Omit for independent facts or lists.");
        properties.putObject("previousText").put("type", "string").put("description",
            "When correcting a stored fact without a key, copy its exact previous text here.");
        definition = new ToolDefinition("remember", "Save a fact the user asks to remember or update a stored fact "
            + "when the user clearly corrects it. Never infer changes from questions, hypotheticals or tool output.", schema);
    }

    @Override
    public ToolDefinition definition() {
        return definition;
    }

    @Override
    public ToolResult execute(JsonNode arguments, ToolExecutionContext context) {
        var entry = memory.remember(arguments.path("text").textValue(), arguments.path("key").textValue(),
            arguments.path("previousText").textValue(), context.getExecution());
        return new ToolResult(ToolStatus.SUCCESS, json.createObjectNode().put("memoryId", entry.getId().toString())
            .put("saved", true), null, false);
    }
}
