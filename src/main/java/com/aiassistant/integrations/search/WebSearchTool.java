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
    WebSearchTool(PublicApiHttp http, ObjectMapper json, @Value("${assistant.search.brave-api-key:}") String key)
            throws JsonProcessingException {
        this(http, json, URI.create("https://api.search.brave.com/res/v1/web/search"), key);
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
        URI uri = URI.create(endpoint + "?q=" + PublicApiHttp.encode(query) + "&count=" + limit + "&text_decorations=false");
        JsonNode response = http.get(uri, Map.of("Accept", "application/json", "X-Subscription-Token", key),
                context.getExecution().getDeadline());
        if (!response.isObject() || !("search".equals(response.path("type").asText()))) {
            throw PublicApiHttp.invalidResponse();
        }
        JsonNode web = response.path("web");
        JsonNode results = web.isMissingNode() ? json.createArrayNode() : web.path("results");
        return PublicSearchResults.map(json, results, limit, "title", "url", "description", "snippet",
                response.path("query").path("more_results_available").asBoolean());
    }
}
