package com.aiassistant.integrations.github;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.tool.Tool;
import com.aiassistant.contracts.tool.ToolDefinition;
import com.aiassistant.contracts.tool.ToolExecutionContext;
import com.aiassistant.contracts.tool.ToolResult;
import com.aiassistant.contracts.tool.ToolStatus;
import com.aiassistant.integrations.PublicApiHttp;
import com.aiassistant.integrations.PublicSearchResults;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

@Configuration(proxyBeanMethods = false)
class GitHubTools {
    private static final Map<String, String> HEADERS = Map.of("Accept", "application/vnd.github+json",
            "X-GitHub-Api-Version", "2022-11-28", "User-Agent", "ai-assistant");
    private static final int MAX_FILE_BYTES = 64 * 1024;
    private static final int MAX_OUTPUT_CHARS = 2048;
    private final PublicApiHttp http;
    private final ObjectMapper json;
    private final URI endpoint;

    @Autowired
    GitHubTools(PublicApiHttp http, ObjectMapper json) {
        this(http, json, URI.create("https://api.github.com"));
    }

    GitHubTools(PublicApiHttp http, ObjectMapper json, URI endpoint) {
        this.http = http;
        this.json = json;
        this.endpoint = endpoint;
    }

    @Bean
    Tool githubSearch() throws JsonProcessingException {
        return tool("github_search", "Search public GitHub repositories", PublicSearchResults.SCHEMA, this::search);
    }

    @Bean
    Tool githubReadFile() throws JsonProcessingException {
        return tool("github_read_file", "Read a UTF-8 text file from a public GitHub repository", """
            {"type":"object","additionalProperties":false,"required":["repository","path"],"properties":{
              "repository":{"type":"string","description":"Repository in owner/name form"},
              "path":{"type":"string","description":"File path relative to the repository root"},
              "ref":{"type":"string","description":"Branch, tag or commit SHA, defaults to the default branch"}
            }}
            """, this::readFile);
    }

    private ToolResult search(JsonNode arguments, ToolExecutionContext context) {
        int limit = PublicSearchResults.limit(arguments);
        JsonNode response = get("/search/repositories?q=" + PublicApiHttp.encode(PublicSearchResults.query(arguments))
                + "&per_page=" + limit, context);
        JsonNode items = response.path("items");
        boolean truncated = response.path("incomplete_results").asBoolean()
                || response.path("total_count").asLong() > items.size();
        return PublicSearchResults.map(json, items, limit, "full_name", "html_url", "description", "description", truncated);
    }

    private ToolResult readFile(JsonNode arguments, ToolExecutionContext context) {
        String repository = arguments.path("repository").asText();
        String path = arguments.path("path").asText();
        String ref = arguments.path("ref").asText();
        if (!repository.matches("[A-Za-z0-9-]{1,39}/[A-Za-z0-9_.-]{1,100}")
                || repository.endsWith("/.") || repository.endsWith("/..")) {
            throw PublicApiHttp.failure(ErrorCode.INVALID_ARGUMENT, "Repository must be in owner/name form", false);
        }
        String[] segments = path.split("/", -1);
        if (path.length() > 1024 || path.contains("\\") || path.chars().anyMatch(Character::isISOControl)
                || Arrays.stream(segments).anyMatch(segment -> segment.isBlank() || ".".equals(segment) || "..".equals(segment))) {
            throw PublicApiHttp.failure(ErrorCode.INVALID_ARGUMENT, "Path must name a file relative to the repository root", false);
        }
        if (arguments.has("ref") && (ref.isBlank() || ref.length() > 256 || ref.chars().anyMatch(Character::isISOControl))) {
            throw PublicApiHttp.failure(ErrorCode.INVALID_ARGUMENT, "Invalid GitHub ref", false);
        }
        String encodedPath = Arrays.stream(segments).map(PublicApiHttp::encode).collect(Collectors.joining("/"));
        JsonNode file = get("/repos/" + repository + "/contents/" + encodedPath
                + (ref.isEmpty() ? "" : "?ref=" + PublicApiHttp.encode(ref)), context);
        if (file.isArray() || file.isObject() && !"file".equals(file.path("type").asText())) {
            throw PublicApiHttp.failure(ErrorCode.INVALID_ARGUMENT, "GitHub path must resolve to a file", false);
        }
        if (file.path("size").asLong() > MAX_FILE_BYTES) {
            throw fileTooLarge();
        }
        String url = file.path("html_url").asText();
        if (!"base64".equals(file.path("encoding").asText()) || !file.path("content").isTextual()
                || !url.startsWith("https://github.com/") || url.length() > 4096) {
            throw PublicApiHttp.invalidResponse();
        }
        String content = decode(file.path("content").textValue());
        var data = json.createObjectNode().put("repository", repository).put("path", path)
                .put("content", PublicSearchResults.prefix(content, MAX_OUTPUT_CHARS)).put("url", url);
        return new ToolResult(ToolStatus.SUCCESS, data, null, content.length() > MAX_OUTPUT_CHARS);
    }

    private static String decode(String encoded) {
        try {
            byte[] bytes = Base64.getDecoder().decode(encoded.replace("\r", "").replace("\n", ""));
            if (bytes.length > MAX_FILE_BYTES) {
                throw fileTooLarge();
            }
            String content = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            if (content.indexOf(0) >= 0) {
                throw PublicApiHttp.failure(ErrorCode.INVALID_ARGUMENT, "GitHub file must be UTF-8 text", false);
            }
            return content;
        } catch (CharacterCodingException e) {
            throw PublicApiHttp.failure(ErrorCode.INVALID_ARGUMENT, "GitHub file must be UTF-8 text", false);
        } catch (IllegalArgumentException e) {
            throw PublicApiHttp.invalidResponse();
        }
    }

    private static ContractException fileTooLarge() {
        return PublicApiHttp.failure(ErrorCode.OUTPUT_LIMIT, "GitHub file exceeds 64 KiB", false);
    }

    private JsonNode get(String path, ToolExecutionContext context) {
        return http.get(URI.create(endpoint + path), HEADERS, context.getExecution().getDeadline());
    }

    private Tool tool(String name, String description, String schema,
            BiFunction<JsonNode, ToolExecutionContext, ToolResult> execute) throws JsonProcessingException {
        var definition = new ToolDefinition(name, description, json.readTree(schema));
        return new Tool() {
            @Override public ToolDefinition definition() { return definition; }
            @Override public ToolResult execute(JsonNode arguments, ToolExecutionContext context) {
                return execute.apply(arguments, context);
            }
        };
    }
}
