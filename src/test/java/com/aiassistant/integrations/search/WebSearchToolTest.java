package com.aiassistant.integrations.search;

import com.aiassistant.agent.DefaultToolExecutor;
import com.aiassistant.agent.DefaultToolRegistry;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.ToolCall;
import com.aiassistant.integrations.PublicApiHttp;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class WebSearchToolTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicReference<String> request = new AtomicReference<>();
    private HttpServer server;
    private URI endpoint;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/search");
        server.start();
    }

    @AfterEach void stop() { server.stop(0); }

    @Test
    void dispatchesSearchAndLimitsOpenWebUiResults() throws Exception {
        reply(200, """
            {"status":true,"items":[
              {"title":"Example","link":"https://example.com","snippet":"Example snippet"},
              {"title":"Next","link":"https://example.org","snippet":"Next snippet"}
            ]}
            """);
        var result = executor("test-key").execute(new ToolCall("call1", "web_search",
                "{\"query\":\"Java & Maven\",\"limit\":1}"), context());
        assertNull(result.getError());
        var item = result.getData().path("results").get(0);
        assertEquals("Example", item.path("title").asText());
        assertEquals("https://example.com", item.path("url").asText());
        assertEquals("Example snippet", item.path("snippet").asText());
        assertEquals(1, result.getData().path("results").size());
        assertTrue(result.isTruncated());
        assertEquals("POST /search Bearer test-key null {\"queries\":[\"Java & Maven\"]}", request.get());
    }

    @Test
    void reportsMissingKeyAndRateLimitWithoutProviderBody() throws Exception {
        reply(429, "private provider detail");
        var call = new ToolCall("call1", "web_search", "{\"query\":\"Java\"}");
        assertEquals(ErrorCode.INTEGRATION_UNAVAILABLE, executor("").execute(call, context()).getError().getCode());
        assertNull(request.get());
        var error = executor("test-key").execute(call, context()).getError();
        assertEquals(ErrorCode.RATE_LIMITED, error.getCode());
        assertTrue(error.isRetryable());
        assertFalse(error.getMessage().contains("private"));
    }

    @Test
    void rejectsOversizeProviderResponse() throws Exception {
        reply(200, "x".repeat(1024 * 1024 + 1));
        var call = new ToolCall("call1", "web_search", "{\"query\":\"Java\"}");
        assertEquals(ErrorCode.OUTPUT_LIMIT, executor("test-key").execute(call, context()).getError().getCode());
    }

    private DefaultToolExecutor executor(String key) throws Exception {
        var tool = new WebSearchTool(new PublicApiHttp(json), json, endpoint, key);
        return new DefaultToolExecutor(new DefaultToolRegistry(List.of(tool)), json);
    }

    private void reply(int status, String body) {
        server.createContext("/search", exchange -> {
            try (exchange) {
                request.set(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " "
                        + exchange.getRequestHeaders().getFirst("Authorization") + " "
                        + exchange.getRequestHeaders().getFirst("Upgrade") + " "
                        + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
    }

    private static ExecutionContext context() {
        return new ExecutionContext(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "1".repeat(32),
                UUID.randomUUID(), ".", Instant.now().plusSeconds(10));
    }
}
