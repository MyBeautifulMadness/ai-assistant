package com.aiassistant.gateway;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.ChatRequest;
import com.aiassistant.contracts.llm.EmbeddingRequest;
import com.aiassistant.contracts.llm.FinishReason;
import com.aiassistant.contracts.llm.Message;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.contracts.llm.ToolCall;
import com.aiassistant.contracts.tool.ToolDefinition;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LiteLlmClientTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicReference<JsonNode> requestBody = new AtomicReference<>();
    private final AtomicReference<String> authorization = new AtomicReference<>();
    private HttpServer server;
    private LiteLlmClient client;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        client = GatewayFixture.client(json, "http://127.0.0.1:" + server.getAddress().getPort() + "/", "test-key", 2);
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void reportsOnlySelectedDeploymentsAndLabelsTheConfiguredPlan() throws Exception {
        reply("/v1/model/info", 200, """
            {"data":[
              {"model_name":"unused","litellm_params":{"model":"openai/gpt-4o-mini"}},
              {"model_name":"chat","litellm_params":{"model":"chatgpt_plan/gpt-6.3-astra","api_key":"private"}},
              {"model_name":"memory","litellm_params":{"model":"hosted_vllm/assistant-embedding-qwen3:4b-local"}}
            ]}
            """);
        var service = new ModelInfoService(client, "chat", "memory", "Plus");
        var info = service.current();
        assertEquals("Bearer test-key", authorization.get());
        assertEquals("GPT-6.3 Astra", info.model());
        assertEquals("OpenAI", info.provider());
        assertEquals("Подписка ChatGPT Plus (по настройке)", info.authentication());
        assertEquals("Qwen3 Embedding 4B (локально)", info.embedding());
        assertFalse(json.writeValueAsString(info).contains("private"));
        assertEquals("Подписка ChatGPT", new ModelInfoService(client, "chat", "memory", "").current().authentication());
    }

    @Test
    void distinguishesLocalAndApiRoutesAndDoesNotGuessMixedPools() {
        reply("/v1/model/info", 200, """
            {"data":[
              {"model_name":"local","litellm_params":{"model":"openai/qwen3:4b-instruct-2507-q4_K_M"}},
              {"model_name":"cloud","litellm_params":{"model":"openai/gpt-4o-mini"}},
              {"model_name":"memory","litellm_params":{"model":"openai/text-embedding-3-small"}},
              {"model_name":"mixed","litellm_params":{"model":"openai/gpt-4o-mini"}},
              {"model_name":"mixed","litellm_params":{"model":"chatgpt_plan/gpt-6.3-astra"}}
            ]}
            """);
        var local = new ModelInfoService(client, "local", "memory", "Plus").current();
        assertEquals("Ollama", local.provider());
        assertFalse(local.getText().contains("Plus"));
        var cloud = new ModelInfoService(client, "cloud", "memory", "Plus").current();
        assertEquals("API-ключ", cloud.authentication());
        assertEquals("text-embedding-3-small", cloud.embedding());
        assertEquals("не определена через LiteLLM", new ModelInfoService(client, "mixed", "memory", "").current().model());
    }

    @Test
    void metadataFailureDoesNotLeakDetailsInModelDescription() {
        reply("/v1/model/info", 403, "{\"error\":\"private\"}");
        var service = new ModelInfoService(client, "chat", "memory", "Plus");
        assertEquals("не определена через LiteLLM", service.current().model());
        assertFalse(service.instruction(Instant.now().plusSeconds(5)).contains("private"));
    }

    @Test
    void planScopeChangesWithDialogOwnerWorkspaceAndModelButNotTask() {
        var owner = UUID.randomUUID();
        var dialog = UUID.randomUUID();
        var workspace = UUID.randomUUID();
        var key = LiteLlmClient.cacheKey(task(owner, dialog, workspace), "sol");
        assertTrue(key.matches("[0-9a-f]{64}"));
        assertEquals(key, LiteLlmClient.cacheKey(task(owner, dialog, workspace), "sol"));
        assertNotEquals(key, LiteLlmClient.cacheKey(task(UUID.randomUUID(), dialog, workspace), "sol"));
        assertNotEquals(key, LiteLlmClient.cacheKey(task(owner, UUID.randomUUID(), workspace), "sol"));
        assertNotEquals(key, LiteLlmClient.cacheKey(task(owner, dialog, UUID.randomUUID()), "sol"));
        assertNotEquals(key, LiteLlmClient.cacheKey(task(owner, dialog, workspace), "astra"));
    }

    private static ExecutionContext task(UUID owner, UUID dialog, UUID workspace) {
        return new ExecutionContext(owner, dialog, UUID.randomUUID(), "1".repeat(32),
                workspace, ".", Instant.now().plusSeconds(5));
    }

    @Test
    void readsTextAndUsageWithoutSendingToolDefinitions() {
        reply("/v1/chat/completions", 200, """
                {"model":"provider-model","choices":[{"finish_reason":"stop",
                  "message":{"role":"assistant","content":"Hello"}}],
                 "usage":{"prompt_tokens":8,"completion_tokens":2}}
                """);
        var response = client.chat(textRequest(), context(Instant.now().plusSeconds(5)));

        assertEquals("Hello", response.getMessage().getContent());
        assertEquals(FinishReason.STOP, response.getFinishReason());
        assertEquals(8, response.getUsage().getInputTokens());
        assertEquals(2, response.getUsage().getOutputTokens());
        assertEquals("Bearer test-key", authorization.get());
        assertEquals("assistant-chat", requestBody.get().path("model").asText());
        assertEquals(64, requestBody.get().path("max_completion_tokens").asInt());
        assertFalse(requestBody.get().has("tools"));
        assertFalse(requestBody.get().has("prompt_cache_key"));
    }

    @Test
    void mapsToolSchemaAndKeepsOriginalIdsAndArgumentStrings() {
        reply("/v1/chat/completions", 200, """
                {"model":"provider-model","choices":[{"finish_reason":"tool_calls",
                  "message":{"role":"assistant","content":null,"tool_calls":[
                    {"id":"next-id","type":"function","function":{"name":"lookup","arguments":"{broken"}}
                  ]}}]}
                """);
        ToolDefinition tool = new ToolDefinition("lookup", "Look up a value",
                json.createObjectNode().put("type", "object"));
        ChatRequest request = new ChatRequest("assistant-chat", List.of(
                new Message(Role.USER, "Look it up", List.of(), null),
                new Message(Role.ASSISTANT, null, List.of(new ToolCall("original-id", "lookup", "{}")), null),
                new Message(Role.TOOL, "{}", List.of(), "original-id")), List.of(tool), 64);

        var response = client.chat(request, context(Instant.now().plusSeconds(5)));

        assertEquals(FinishReason.TOOL_CALLS, response.getFinishReason());
        assertEquals("next-id", response.getMessage().getToolCalls().getFirst().getId());
        assertEquals("{broken", response.getMessage().getToolCalls().getFirst().getArguments());
        assertNull(response.getUsage());
        assertEquals("original-id", requestBody.get().at("/messages/1/tool_calls/0/id").asText());
        assertEquals("original-id", requestBody.get().at("/messages/2/tool_call_id").asText());
        assertEquals("object", requestBody.get().at("/tools/0/function/parameters/type").asText());
    }

    @Test
    void returnsEmbeddingsInInputOrder() {
        reply("/v1/embeddings", 200, """
                {"model":"embedding-model","data":[{"index":1,"embedding":[3,4]},
                  {"index":0,"embedding":[1,2]}],"usage":{"prompt_tokens":5,"total_tokens":5}}
                """);
        var response = client.embed(new EmbeddingRequest("assistant-embedding", List.of("first", "second")),
                context(Instant.now().plusSeconds(5)));

        assertEquals(List.of(List.of(1.0, 2.0), List.of(3.0, 4.0)), response.getVectors());
        assertEquals("first", requestBody.get().at("/input/0").asText());
        assertEquals(0, response.getUsage().getOutputTokens());
        assertFalse(requestBody.get().has("prompt_cache_key"));
    }

    @Test
    void reportsProviderContextOverflow() {
        reply("/v1/chat/completions", 400, """
            {"error":{"code":"context_length_exceeded"}}
            """);
        var error = assertThrows(ContractException.class,
            () -> client.chat(textRequest(), context(Instant.now().plusSeconds(5))));
        assertEquals(ErrorCode.CONTEXT_OVERFLOW, error.getError().getCode());
    }

    @Test
    void reportsDiscardedOverLimitAnswerSeparatelyFromMalformedJson() {
        reply("/v1/chat/completions", 200, """
                {"model":"provider-model","choices":[{"finish_reason":"length",
                  "message":{"role":"assistant","content":null}}],
                 "usage":{"prompt_tokens":8084,"completion_tokens":5835}}
                """);
        var error = assertThrows(ContractException.class,
                () -> client.chat(textRequest(), context(Instant.now().plusSeconds(5))));
        assertEquals(ErrorCode.OUTPUT_LIMIT, error.getError().getCode());
    }

    @Test
    void limitsDevelopmentByTimeRemainingForCommitAndChecks() {
        assertEquals(240,LiteLlmClient.developmentSeconds(java.time.Duration.ofSeconds(300)));
        assertEquals(155,LiteLlmClient.developmentSeconds(java.time.Duration.ofSeconds(180)));
        assertThrows(ContractException.class, () -> LiteLlmClient.developmentSeconds(java.time.Duration.ofSeconds(25)));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"502, LLM_UNAVAILABLE","504, TIMEOUT","422, LLM_REJECTED"})
    void distinguishesGatewayAndProviderFailures(int status,ErrorCode expected) {
        reply("/v1/chat/completions",status,"{}");
        var failure=assertThrows(ContractException.class,
                () -> client.chat(textRequest(),context(Instant.now().plusSeconds(5))));
        assertEquals(expected,failure.getError().getCode());
    }

    @Test
    void refusesToApplyFilteredOutput() {
        reply("/v1/chat/completions",200,"""
            {"model":"provider-model","choices":[{"finish_reason":"content_filter",
              "message":{"role":"assistant","content":"Declined"}}],"usage":{"prompt_tokens":8,"completion_tokens":2}}
            """);
        assertEquals(ErrorCode.LLM_REJECTED,assertThrows(ContractException.class,
                () -> client.chat(textRequest(),context(Instant.now().plusSeconds(5)))).getError().getCode());
    }

    @Test
    void rejectsMalformedSuccessfulResponse() {
        reply("/v1/chat/completions", 200, "{");

        var error = assertThrows(ContractException.class,
                () -> client.chat(textRequest(), context(Instant.now().plusSeconds(5))));
        assertEquals(ErrorCode.LLM_PROTOCOL_ERROR, error.getError().getCode());
    }

    @Test
    void mapsRateLimitWithoutLeakingResponseBody() {
        reply("/v1/chat/completions", 429, "sensitive upstream detail");

        var error = assertThrows(ContractException.class,
                () -> client.chat(textRequest(), context(Instant.now().plusSeconds(5))));
        assertEquals(ErrorCode.RATE_LIMITED, error.getError().getCode());
        assertFalse(error.getMessage().contains("sensitive upstream detail"));
    }

    @Test
    void mapsLiteLlmBudgetRejectionOnChat() {
        reply("/v1/chat/completions", 422, """
            {"error":{"type":"budget_exceeded","message":"sensitive upstream detail","code":"422"}}
            """);

        var error = assertThrows(ContractException.class,
            () -> client.chat(textRequest(), context(Instant.now().plusSeconds(5))));
        assertEquals(ErrorCode.BUDGET_EXCEEDED, error.getError().getCode());
        assertFalse(error.getError().isRetryable());
        assertFalse(error.getMessage().contains("sensitive upstream detail"));
    }

    @Test
    void mapsProviderCreditExhaustionOnEmbeddings() {
        reply("/v1/embeddings", 429, """
            {"error":{"type":"throttling_error","provider_specific_fields":{"code":"credit_balance_exhausted"}}}
            """);

        var request = new EmbeddingRequest("assistant-embedding", List.of("text"));
        var error = assertThrows(ContractException.class,
            () -> client.embed(request, context(Instant.now().plusSeconds(5))));
        assertEquals(ErrorCode.BUDGET_EXCEEDED, error.getError().getCode());
        assertFalse(error.getError().isRetryable());
    }

    @Test
    void refusesToRouteToAnUnexpectedSolDeployment() {
        reply("/v1/model/info", 200, """
            {"data":[
              {"model_name":"assistant-chat","litellm_params":{"model":"chatgpt_plan/gpt-6.3-astra"}},
              {"model_name":"assistant-sol","litellm_params":{"model":"openai/gpt-4o-mini"}}
            ]}
            """);
        var error = assertThrows(ContractException.class,
                () -> client.chat(textRequest(), context(Instant.now().plusSeconds(5))));
        assertEquals(ErrorCode.LLM_UNAVAILABLE, error.getError().getCode());
        assertTrue(error.getMessage().contains("Sol"));
    }

    @Test
    void refusesToSendAfterDeadline() {
        var error = assertThrows(ContractException.class,
                () -> client.chat(textRequest(), context(Instant.EPOCH)));
        assertEquals(ErrorCode.DEADLINE_EXCEEDED, error.getError().getCode());
    }

    private void reply(String path, int status, String body) {
        server.createContext(path, exchange -> {
            try (exchange) {
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                requestBody.set(json.readTree(exchange.getRequestBody()));
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
    }

    private static ChatRequest textRequest() {
        return new ChatRequest("assistant-chat",
                List.of(new Message(Role.USER, "Hello", List.of(), null)), List.of(), 64);
    }

    private static ExecutionContext context(Instant deadline) {
        return new ExecutionContext(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "1234567890abcdef1234567890abcdef", UUID.randomUUID(), ".", deadline);
    }
}
