package com.aiassistant.integrations.search;

import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.tool.Tool;
import com.aiassistant.contracts.tool.ToolDefinition;
import com.aiassistant.contracts.tool.ToolExecutionContext;
import com.aiassistant.contracts.tool.ToolResult;
import com.aiassistant.integrations.PublicApiHttp;
import com.aiassistant.integrations.PublicSearchResults;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Map;

@Component
class WebSearchTool implements Tool {
    private final PublicApiHttp http;
    private final ObjectMapper json;
    private final URI endpoint;
    private final String key;
    private final ToolDefinition definition;

    @Autowired
    WebSearchTool(PublicApiHttp http, ObjectMapper json,
            @Value("${assistant.search.open-webui-url}") String baseUrl,
            @Value("${assistant.search.open-webui-api-key:}") String key)
            throws JsonProcessingException {
        this(http, json, URI.create(baseUrl.replaceAll("/+$", "") + "/api/v1/retrieval/process/web/search"), key);
    }

    WebSearchTool(PublicApiHttp http, ObjectMapper json, URI endpoint, String key) throws JsonProcessingException {
        this.http = http;
        this.json = json;
        this.endpoint = endpoint;
        this.key = key.strip();
        definition = new ToolDefinition("web_search", "Search public web pages and return titles, links and snippets",
                json.readTree(PublicSearchResults.SCHEMA));
    }

    @Override public ToolDefinition definition() { return definition; }

    @Override
    public ToolResult execute(JsonNode arguments, ToolExecutionContext context) {
        String query = PublicSearchResults.query(arguments);
        int limit = PublicSearchResults.limit(arguments);
        if (key.isEmpty()) {
            throw PublicApiHttp.failure(ErrorCode.INTEGRATION_UNAVAILABLE, "Web search is not configured", false);
        }
        var request = json.createObjectNode();
        request.putArray("queries").add(query);
        JsonNode response = http.postJson(endpoint, Map.of("Accept", "application/json", "Authorization", "Bearer " + key), request,
                context.getExecution().getDeadline());
        if (!response.isObject() || !response.path("status").asBoolean()) {
            throw PublicApiHttp.invalidResponse();
        }
        return PublicSearchResults.map(json, response.path("items"), limit, "title", "link", "snippet", "snippet", false);
    }
}
