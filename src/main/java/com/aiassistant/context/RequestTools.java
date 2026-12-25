package com.aiassistant.context;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.tool.Tool;
import com.aiassistant.contracts.tool.ToolDefinition;
import com.aiassistant.contracts.tool.ToolExecutionContext;
import com.aiassistant.contracts.tool.ToolRegistry;
import com.aiassistant.contracts.tool.ToolResult;
import com.aiassistant.contracts.tool.ToolStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;

/** A normal, checkpointed tool call. It resolves schemas only and never invokes the requested tools. */
@Component
@ConditionalOnProperty(name = "assistant.context.dynamic-tools", havingValue = "true", matchIfMissing = true)
final class RequestTools implements Tool {
    static final String NAME = "request_tools";
    private final ToolDefinition definition;
    private final ObjectProvider<ToolRegistry> registry;
    private final ObjectMapper json;

    RequestTools(ObjectMapper json, ObjectProvider<ToolRegistry> registry) {
        this.json = json;
        this.registry = registry;
        var schema = json.createObjectNode().put("type", "object").put("additionalProperties", false);
        schema.putArray("required").add("names");
        schema.putObject("properties").putObject("names").put("type", "array")
                .putObject("items").put("type", "string");
        definition = new ToolDefinition(NAME, "If a needed tool is missing, request 1-8 names for the next step. "
                + "This only loads schemas. Then call the tools separately.", schema);
    }

    static ToolDefinition forMissing(ToolDefinition loader, List<String> missing) {
        var schema = loader.getParameters();
        var values = ((com.fasterxml.jackson.databind.node.ObjectNode) schema.at("/properties/names/items")).putArray("enum");
        missing.forEach(values::add);
        return new ToolDefinition(NAME, loader.getDescription(), schema);
    }

    @Override
    public ToolDefinition definition() {
        return definition;
    }

    @Override
    public ToolResult execute(JsonNode arguments, ToolExecutionContext context) {
        var names = arguments.path("names");
        if (!names.isArray() || names.isEmpty() || names.size() > 8) throw invalid();
        var selected = new LinkedHashSet<String>();
        var tools = registry.getObject();
        for (var item : names) {
            String name = item.asText();
            if (!item.isTextual() || NAME.equals(name) || ReadToolResult.NAME.equals(name)
                    || tools.find(name, context.getExecution()).isEmpty()) throw invalid();
            selected.add(name);
        }
        var data = json.createObjectNode();
        data.set("enabled", json.valueToTree(selected));
        return new ToolResult(ToolStatus.SUCCESS, data, null, false);
    }

    private static ContractException invalid() {
        return new ContractException(new ErrorInfo(ErrorCode.INVALID_ARGUMENT,
                "Request 1-8 exact names from the available tools list.", false));
    }
}
