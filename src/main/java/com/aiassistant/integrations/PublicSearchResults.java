package com.aiassistant.integrations;

import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.tool.ToolResult;
import com.aiassistant.contracts.tool.ToolStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;

public final class PublicSearchResults {
    public static final String SCHEMA = """
        {"type":"object","additionalProperties":false,"required":["query"],"properties":{
          "query":{"type":"string"},
          "limit":{"type":"integer","minimum":1,"maximum":10,"description":"Maximum results, defaults to 5"}
        }}
        """;

    private PublicSearchResults() {}

    public static String query(JsonNode arguments) {
        String query = arguments.path("query").asText().strip();
        if (query.isBlank() || query.length() > 256 || query.split("\\s+").length > 50) {
            throw PublicApiHttp.failure(ErrorCode.INVALID_ARGUMENT, "Search query must contain 1–256 characters and at most 50 words", false);
        }
        return query;
    }

    public static int limit(JsonNode arguments) {
        return arguments.path("limit").asInt(5);
    }

    public static ToolResult map(ObjectMapper json, JsonNode items, int limit, String titleField,
            String urlField, String textField, String outputTextField, boolean truncated) {
        if (!items.isArray()) {
            throw PublicApiHttp.invalidResponse();
        }
        var data = json.createObjectNode();
        var results = data.putArray("results");
        for (JsonNode item : items) {
            if (results.size() == limit) {
                truncated = true;
                break;
            }
            String title = item.path(titleField).asText("");
            String url = item.path(urlField).asText("");
            String description = item.path(textField).asText("");
            if (title.isBlank() || !isWebUrl(url)) {
                throw PublicApiHttp.invalidResponse();
            }
            results.addObject().put("title", prefix(title, 200)).put("url", url)
                    .put(outputTextField, prefix(description, 400));
            truncated |= title.length() > 200 || description.length() > 400;
        }
        return new ToolResult(ToolStatus.SUCCESS, data, null, truncated);
    }

    private static boolean isWebUrl(String url) {
        try {
            URI uri = URI.create(url);
            return url.length() <= 2048 && uri.getHost() != null && uri.getUserInfo() == null
                    && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static String prefix(String text, int limit) {
        if (text.length() <= limit) {
            return text;
        }
        int end = Character.isHighSurrogate(text.charAt(limit - 1)) ? limit - 1 : limit;
        return text.substring(0, end);
    }
}
