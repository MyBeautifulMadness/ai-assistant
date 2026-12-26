package com.aiassistant.context;

import com.aiassistant.contracts.tool.ToolDefinition;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Set;
import java.util.StringJoiner;

import static com.aiassistant.context.ChatTokens.text;

/** Estimate how the subscription bridge presents function signatures. Never rewrite the transmitted schema. */
final class ToolSchemaTokens {
    // Empirical framing for a non-empty namespace. The December 2026 paired probes measured
    // +246 tokens for one enum-based loader, and ~1,019 for 18 ordinary functions together.
    private static final int NAMESPACE = 104;
    private static final int FUNCTION = 12;
    private static final int PARAMETER = 3;
    private static final Set<String> STRUCTURAL = Set.of("type", "properties", "required", "additionalProperties",
            "items", "description", "enum", "minimum", "maximum");

    private ToolSchemaTokens() {}

    static int estimate(List<ToolDefinition> tools) {
        if (tools.isEmpty()) return 0;
        int tokens = NAMESPACE;
        for (var tool : tools) {
            tokens += FUNCTION + text(tool.getName()) + text(tool.getDescription()) + schema(tool.getParameters(), 0);
        }
        return tokens;
    }

    private static int schema(JsonNode node, int depth) {
        // Keep unknown MCP constructs (unions, references, patterns, defaults...) in full.
        if (depth >= 16 || !node.isObject() || !node.path("type").isTextual()
                || node.properties().stream().anyMatch(field -> !STRUCTURAL.contains(field.getKey()))) {
            return text(node.toString());
        }
        int tokens = text(node.path("description").asText(""));
        if (node.path("enum").isArray()) {
            var alternatives = new StringJoiner(" | ");
            node.path("enum").forEach(option -> alternatives.add(option.toString()));
            tokens += text(alternatives.toString());
        } else {
            switch (node.path("type").asText()) {
                case "object" -> {
                    if (depth > 0) tokens += 2;
                    for (var field : node.path("properties").properties()) {
                        tokens += PARAMETER + text(field.getKey()) + schema(field.getValue(), depth + 1);
                    }
                    if (node.path("additionalProperties").isObject()) {
                        tokens += PARAMETER + schema(node.path("additionalProperties"), depth + 1);
                    }
                }
                case "array" -> tokens += 2 + schema(node.path("items"), depth + 1);
                default -> tokens += text(node.path("type").asText());
            }
        }
        if (node.has("minimum")) tokens += 1 + text(node.get("minimum").toString());
        if (node.has("maximum")) tokens += 1 + text(node.get("maximum").toString());
        return tokens;
    }
}
