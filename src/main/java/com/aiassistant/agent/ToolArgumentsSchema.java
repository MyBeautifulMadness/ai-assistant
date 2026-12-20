package com.aiassistant.agent;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

final class ToolArgumentsSchema {
    private static final Map<String, Set<String>> TYPE_KEYWORDS = Map.of(
            "object", Set.of("properties", "required", "additionalProperties"),
            "array", Set.of("items"),
            "string", Set.of("enum"),
            "integer", Set.of("minimum", "maximum"),
            "number", Set.of("minimum", "maximum"),
            "boolean", Set.of(),
            "null", Set.of());

    private ToolArgumentsSchema() {}

    static void checkDefinition(JsonNode schema) {
        if (!"object".equals(schema.path("type").asText())) {
            throw invalidSchema();
        }
        checkSchema(schema);
    }

    private static void checkSchema(JsonNode schema) {
        String type = schema.path("type").asText();
        Set<String> keywords = TYPE_KEYWORDS.get(type);
        if (!schema.isObject() || !schema.path("type").isTextual() || keywords == null) {
            throw invalidSchema();
        }
        for (var field : schema.properties()) {
            switch (field.getKey()) {
                case "type" -> { }
                case "description", "title" -> {
                    if (!field.getValue().isTextual()) {
                        throw invalidSchema();
                    }
                }
                case "enum" -> {
                    var values = field.getValue();
                    if (!keywords.contains("enum") || !values.isArray() || values.isEmpty()) throw invalidSchema();
                    Set<String> seen = new HashSet<>();
                    for (var value : values) {
                        if (!value.isTextual() || !seen.add(value.textValue())) throw invalidSchema();
                    }
                }
                case "minimum", "maximum" -> {
                    if (!keywords.contains(field.getKey()) || !field.getValue().isNumber()) {
                        throw invalidSchema();
                    }
                }
                default -> {
                    if (!keywords.contains(field.getKey())) {
                        throw invalidSchema();
                    }
                }
            }
        }
        if ("object".equals(type)) {
            checkObjectSchema(schema);
        }
        if (schema.has("items")) {
            checkSchema(schema.get("items"));
        }
        if (schema.has("minimum") && schema.has("maximum")
                && schema.get("minimum").decimalValue().compareTo(schema.get("maximum").decimalValue()) > 0) {
            throw invalidSchema();
        }
    }

    private static void checkObjectSchema(JsonNode schema) {
        JsonNode properties = schema.path("properties");
        if (!properties.isMissingNode()) {
            if (!properties.isObject()) {
                throw invalidSchema();
            }
            properties.forEach(ToolArgumentsSchema::checkSchema);
        }
        if (schema.has("required")) {
            JsonNode required = schema.get("required");
            if (!required.isArray()) {
                throw invalidSchema();
            }
            Set<String> names = new HashSet<>();
            for (JsonNode name : required) {
                if (!name.isTextual() || !names.add(name.textValue())) {
                    throw invalidSchema();
                }
            }
        }
        if (schema.has("additionalProperties") && !schema.get("additionalProperties").isBoolean()) {
            throw invalidSchema();
        }
    }

    static boolean accepts(JsonNode schema, JsonNode value) {
        if (value == null) {
            return false;
        }
        return switch (schema.path("type").asText()) {
            case "object" -> value.isObject() && acceptsObject(schema, value);
            case "array" -> value.isArray() && acceptsItems(schema.path("items"), value);
            case "string" -> value.isTextual() && (!schema.has("enum")
                    || schema.path("enum").valueStream().anyMatch(value::equals));
            case "integer" -> value.isNumber() && value.decimalValue().stripTrailingZeros().scale() <= 0
                    && acceptsBounds(schema, value);
            case "number" -> value.isNumber() && acceptsBounds(schema, value);
            case "boolean" -> value.isBoolean();
            case "null" -> value.isNull();
            default -> false;
        };
    }

    private static boolean acceptsBounds(JsonNode schema, JsonNode value) {
        var number = value.decimalValue();
        return (!schema.has("minimum") || number.compareTo(schema.get("minimum").decimalValue()) >= 0)
                && (!schema.has("maximum") || number.compareTo(schema.get("maximum").decimalValue()) <= 0);
    }

    private static boolean acceptsObject(JsonNode schema, JsonNode value) {
        for (JsonNode name : schema.path("required")) {
            if (!value.has(name.textValue())) {
                return false;
            }
        }
        JsonNode properties = schema.path("properties");
        boolean allowAdditional = schema.path("additionalProperties").asBoolean(true);
        for (var field : value.properties()) {
            JsonNode property = properties.get(field.getKey());
            if (property == null ? !allowAdditional : !accepts(property, field.getValue())) {
                return false;
            }
        }
        return true;
    }

    private static boolean acceptsItems(JsonNode items, JsonNode value) {
        if (!items.isMissingNode()) {
            for (JsonNode item : value) {
                if (!accepts(items, item)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static ContractException invalidSchema() {
        return new ContractException(new ErrorInfo(ErrorCode.INVALID_ARGUMENT,
                "Unsupported or invalid tool argument schema", false));
    }
}
