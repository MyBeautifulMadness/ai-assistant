package com.aiassistant.interfaces.telegram;

import com.aiassistant.AssistantApplication;
import com.aiassistant.budget.BudgetController;
import com.aiassistant.budget.subscription.SubscriptionMonitor;
import com.aiassistant.cli.AssistantCli;
import com.aiassistant.config.OwnerIdentity;
import com.aiassistant.gateway.ModelInfoService;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.ChatRequest;
import com.aiassistant.contracts.llm.ChatResponse;
import com.aiassistant.contracts.llm.EmbeddingResponse;
import com.aiassistant.contracts.llm.FinishReason;
import com.aiassistant.contracts.llm.LlmClient;
import com.aiassistant.contracts.llm.ToolCall;
import com.aiassistant.contracts.llm.Message;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.memory.JdbcMessageHistory;
import com.aiassistant.mcp.DemoMcpServer;
import java.util.List;
import com.aiassistant.contracts.memory.ConversationService;
import com.aiassistant.contracts.memory.MemoryService;
import com.aiassistant.contracts.task.TaskService;
import com.aiassistant.contracts.task.Channel;
import com.aiassistant.contracts.task.SubmitTaskRequest;
import com.aiassistant.contracts.tool.ToolExecutor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "D_TASK_TEST_DB_URL", matches = "jdbc:postgresql:.+")
class TaskChannelsIntegrationTest {
    private static final long TELEGRAM_USER = 10101;
    private final UUID owner = UUID.randomUUID();
    private final UUID workspace = UUID.randomUUID();
    private final String token = UUID.randomUUID().toString();
    private final String schema = "task_test_" + UUID.randomUUID().toString().replace("-", "");
    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void demonstratesAgentFailureHandlingThroughHttpGateway(@TempDir Path root) throws Exception {
        prepareDatabase();
        Path directory = Files.createDirectories(root.resolve(owner.toString()).resolve(workspace.toString()));
        Files.writeString(directory.resolve("note.txt"), "demo workspace note");

        try (var gateway = new DemoGateway();
             var started = launch(new SpringApplicationBuilder(AssistantApplication.class), true, false,
                "--assistant.sandbox.workspace-root=" + root,
                "--assistant.llm.base-url=" + gateway.baseUrl(),
                "--assistant.llm.api-key=demo-virtual-key",
                "--assistant.budget.daily-usd=60",
                "--assistant.llm.max-iterations=2")) {
            Api api = api(started);
            JdbcTemplate db = started.getBean(JdbcTemplate.class);

            var unavailable = runDemoTask(api, db, gateway, "Gateway unavailable",
                embedding(), chat(503, "{\"error\":{\"message\":\"private-upstream-detail\"}}"));
            assertFailure(unavailable.result(), ErrorCode.LLM_UNAVAILABLE, true);
            assertThat(api.request("budget", null, null, true).body().path("unknownUsd").decimalValue())
                .isEqualByComparingTo("26.12");

            var limited = runDemoTask(api, db, gateway, "Gateway rate limit",
                embedding(), chat(429, "{\"error\":{\"type\":\"throttling_error\"}}"));
            assertFailure(limited.result(), ErrorCode.RATE_LIMITED, true);

            var budget = runDemoTask(api, db, gateway, "Chat budget exhausted",
                embedding(), chat(422, "{\"error\":{\"type\":\"budget_exceeded\",\"message\":\"private-upstream-detail\"}}"));
            assertFailure(budget.result(), ErrorCode.BUDGET_EXCEEDED, false);

            var embeddingBudget = runDemoTask(api, db, gateway, "Embedding budget exhausted",
                new GatewayReply("/v1/embeddings", 422, "{\"error\":{\"type\":\"budget_exceeded\"}}"));
            assertFailure(embeddingBudget.result(), ErrorCode.BUDGET_EXCEEDED, false);
            assertThat(api.request("budget", null, null, true).body().path("unknownUsd").decimalValue())
                .isEqualByComparingTo("26.12");

            var iterations = runDemoTask(api, db, gateway, "Iteration limit",
                embedding(), toolCalls(List.of(new ToolCall("missing-1", "unknown", "{}"))),
                toolCalls(List.of(new ToolCall("missing-2", "unknown", "{}"))));
            assertFailure(iterations.result(), ErrorCode.ITERATION_LIMIT, false);

            var recovered = runDemoTask(api, db, gateway, "Recover after an unknown tool",
                embedding(), toolCalls(List.of(new ToolCall("missing-3", "unknown", "{}"),
                    new ToolCall("file-1", "read_file", "{\"path\":\"note.txt\"}"))),
                answer("Demo complete"));
            assertThat(recovered.result().path("status").asText()).isEqualTo("SUCCEEDED");
            assertThat(recovered.result().path("answer").asText()).isEqualTo("Demo complete");
            var results = new ArrayList<JsonNode>();
            recovered.calls().getLast().body().path("messages").forEach(message -> {
                if ("tool".equals(message.path("role").asText())) {
                    results.add(message);
                }
            });
            assertThat(results).extracting(message -> message.path("tool_call_id").asText())
                .containsExactly("missing-3", "file-1");
            assertThat(json.readTree(results.get(0).path("content").asText()).at("/error/code").asText())
                .isEqualTo("UNKNOWN_TOOL");
            assertThat(json.readTree(results.get(1).path("content").asText()).path("data").toString())
                .contains("demo workspace note");
        }
    }

    @Test
    void routesBothModelsEndToEndAndDeliversOnlyOneStopNotice(@TempDir Path root) throws Exception {
        prepareDatabase();
        Files.createDirectories(root.resolve(owner.toString()).resolve(workspace.toString()));
        try (var gateway = new DemoGateway(false, true);
             var app = launch(new SpringApplicationBuilder(AssistantApplication.class), true, false,
                     "--assistant.sandbox.workspace-root=" + root,
                     "--assistant.llm.base-url=" + gateway.baseUrl(),
                     "--assistant.llm.api-key=demo-virtual-key",
                     "--assistant.llm.window-tokens=32768")) {
            Api api = api(app);
            var db = app.getBean(JdbcTemplate.class);
            var client = mock(TelegramClient.class);
            var bot = bot(app, client);
            var info = api.request("model", null, null, true).body().path("text").asText();
            assertThat(info).contains("GPT-6.3 Astra", "GPT-6.2 Sol").doesNotContain("never-expose-me");
            bot.handleUpdate(42, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/model"));
            verify(client).send(TELEGRAM_USER, info);
            assertThat(runCli(app, root, "/model\n/exit\n", "chat").replace("\r", "")).contains(info);
            var simple = runDemoTask(api, db, gateway, "Напиши тесты системы морали",
                    embedding(), answer("OK"));
            var complex = runDemoTask(api, db, gateway, "Спроектируй архитектуру системы морали",
                    embedding(), answer("OK"));
            assertThat(simple.calls().getLast().body().path("model").asText()).isEqualTo("assistant-sol");
            assertThat(simple.calls().getLast().body().at("/messages/0/content").asText()).contains("GPT-6.2 Sol");
            assertThat(complex.calls().getLast().body().path("model").asText()).isEqualTo("assistant-chat");
            assertThat(complex.calls().getLast().body().at("/messages/0/content").asText()).contains("GPT-6.3 Astra");
            assertThat(db.queryForList("""
                    SELECT routing_reason FROM llm_budget_calls
                    WHERE operation='CHAT' AND state='SETTLED' AND estimated_usd > 0
                    ORDER BY started_at
                    """, String.class)).containsExactly("DEVELOPMENT", "ARCHITECTURE");
            bot.deliverBudgetNotice();
            verify(client, never()).send(eq(TELEGRAM_USER), contains("менее 3%"));
            db.update("""
                    INSERT INTO llm_budget_calls (id, budget_day, task_id, workload, model, operation,
                        started_at, finished_at, state, maximum_usd, cost_usd)
                    SELECT ?, budget_day, ?, 'BACKGROUND', 'chatgpt_plan/gpt-6.2-sol', 'CHAT',
                        now(), now(), 'SETTLED', limit_usd * 0.84, limit_usd * 0.84 FROM llm_budget_days
                    """, UUID.randomUUID(), UUID.randomUUID());
            assertThat(api.request("budget", null, null, true).body().path("routingMode").asText()).isEqualTo("STOP");
            bot.deliverBudgetNotice();
            bot.deliverBudgetNotice();
            verify(client, times(1)).send(eq(TELEGRAM_USER), contains("менее 3%"));
        }
    }

    private DemoTask runDemoTask(Api api, JdbcTemplate db, DemoGateway gateway, String text,
            GatewayReply... replies) throws Exception {
        gateway.replies.addAll(List.of(replies));
        var conversation = api.request("conversations", "{\"title\":\"A08 demo\"}", null, true);
        assertThat(conversation.status()).isEqualTo(201);
        String path = "conversations/" + conversation.body().path("number").asLong() + "/tasks";
        var submission = api.request(path, json.createObjectNode().put("text", text).toString(),
            UUID.randomUUID(), true);
        assertThat(submission.status()).isEqualTo(202);
        UUID task = UUID.fromString(submission.body().path("id").asText());
        var result = awaitTerminal(api, task);

        String traceId = db.queryForObject("SELECT trace_id FROM tasks WHERE id = ?", String.class, task);
        var calls = new ArrayList<GatewayCall>();
        gateway.calls.drainTo(calls);
        assertThat(gateway.replies).isEmpty();
        assertThat(calls).extracting(GatewayCall::path)
            .containsExactly(java.util.Arrays.stream(replies).map(GatewayReply::path).toArray(String[]::new));
        assertThat(calls).allSatisfy(call -> {
            assertThat(call.traceparent()).matches("00-" + traceId + "-[0-9a-f]{16}-01");
            assertThat(call.authorization()).isEqualTo("Bearer demo-virtual-key");
        });
        return new DemoTask(result, calls);
    }

    private static void assertFailure(JsonNode result, ErrorCode code, boolean retryable) {
        assertThat(result.path("status").asText()).isEqualTo("FAILED");
        assertThat(result.at("/error/code").asText()).isEqualTo(code.name());
        assertThat(result.at("/error/retryable").asBoolean()).isEqualTo(retryable);
        assertThat(result.toString()).doesNotContain("private-upstream-detail");
    }

    private static GatewayReply chat(int status, String body) {
        return new GatewayReply("/v1/chat/completions", status, body);
    }

    private GatewayReply answer(String text) {
        var response = json.createObjectNode().put("model", "assistant-chat");
        response.putObject("usage").put("prompt_tokens", 100).put("completion_tokens", 10)
            .putObject("prompt_tokens_details").put("cached_tokens", 50).put("cache_write_tokens", 20);
        response.putArray("choices").addObject().put("finish_reason", "stop")
            .putObject("message").put("role", "assistant").put("content", text);
        return chat(200, response.toString());
    }

    private GatewayReply embedding() {
        var response = json.createObjectNode().put("model", "assistant-embedding");
        response.putObject("usage").put("prompt_tokens", 10);
        var vector = response.putArray("data").addObject().put("index", 0).putArray("embedding");
        for (int i = 0; i < 1536; i++) {
            vector.add(1.0);
        }
        return new GatewayReply("/v1/embeddings", 200, response.toString());
    }

    private GatewayReply toolCalls(List<ToolCall> calls) {
        var response = json.createObjectNode().put("model", "assistant-chat");
        response.putObject("usage").put("prompt_tokens", 100).put("completion_tokens", 10);
        var choice = response.putArray("choices").addObject().put("finish_reason", "tool_calls");
        var requested = choice.putObject("message").put("role", "assistant").putArray("tool_calls");
        for (ToolCall call : calls) {
            requested.addObject().put("id", call.getId()).put("type", "function").putObject("function")
                .put("name", call.getName()).put("arguments", call.getArguments());
        }
        return chat(200, response.toString());
    }

    private record DemoTask(JsonNode result, List<GatewayCall> calls) {}
    private record GatewayReply(String path, int status, String body) {}
    private record GatewayCall(String path, String traceparent, String authorization, JsonNode body) {}

    private final class DemoGateway implements AutoCloseable {
        private final HttpServer server;
        private final LinkedBlockingQueue<GatewayReply> replies = new LinkedBlockingQueue<>();
        private final LinkedBlockingQueue<GatewayCall> calls = new LinkedBlockingQueue<>();

        DemoGateway() throws java.io.IOException {
            this(false);
        }

        DemoGateway(boolean local) throws java.io.IOException {
            this(local, false);
        }

        DemoGateway(boolean local, boolean dual) throws java.io.IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/model/info", exchange -> {
                try (exchange) {
                    var config = json.createObjectNode();
                    var routes = config.putArray("data");
                    routes.addObject().put("model_name", "assistant-chat").putObject("litellm_params")
                            .put("model", local ? "openai/qwen3:4b-instruct-2507-q4_K_M" : "chatgpt_plan/gpt-6.3-astra")
                            .put("api_key", "never-expose-me");
                    routes.addObject().put("model_name", "assistant-embedding").putObject("litellm_params")
                            .put("model", local ? "hosted_vllm/assistant-embedding-qwen3:4b-local"
                                    : "openai/text-embedding-3-small");
                    if (dual) routes.addObject().put("model_name", "assistant-sol").putObject("litellm_params")
                            .put("model", "chatgpt_plan/gpt-6.2-sol");
                    byte[] data = json.writeValueAsBytes(config);
                    exchange.sendResponseHeaders(200, data.length);
                    exchange.getResponseBody().write(data);
                }
            });
            server.createContext("/", exchange -> {
                try (exchange) {
                    String path = exchange.getRequestURI().getPath();
                    var headers = exchange.getRequestHeaders();
                    var request = json.readTree(exchange.getRequestBody());
                    calls.add(new GatewayCall(path, headers.getFirst("traceparent"),
                        headers.getFirst("Authorization"), request));
                    var reply = replies.poll();
                    if (reply == null || !reply.path().equals(path)) {
                        exchange.sendResponseHeaders(500, -1);
                        return;
                    }
                    byte[] content = reply.body().getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(reply.status(), content.length);
                    exchange.getResponseBody().write(content);
                }
            });
            server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    @Test
    void recoveryResumesOnlyTheUnfinishedToolAndGivesOwnerPriority(@TempDir Path root) throws Exception {
        prepareDatabase();
        Path directory = Files.createDirectories(root.resolve(owner.toString()).resolve(workspace.toString()));
        var executed = new java.util.concurrent.CopyOnWriteArrayList<String>();
        try (var gateway = new DemoGateway(true)) {
            String[] config = {"--assistant.sandbox.workspace-root=" + root, "--assistant.llm.base-url=" + gateway.baseUrl(),
                    "--assistant.host.from=00:00", "--assistant.host.until=00:00", "--assistant.host.buffer=0s"};
            UUID task;
            var builder = new SpringApplicationBuilder(AssistantApplication.class);
            builder.initializers(ctx -> ((GenericApplicationContext) ctx).registerBean("pauseAfterFirst",
                    ToolExecutor.class, () -> (call, execution) -> {
                        executed.add(call.getId());
                        var result = ctx.getBean(com.aiassistant.agent.DefaultToolExecutor.class).execute(call, execution);
                        UUID other = ctx.getBean(ConversationService.class).create(owner, "priority").getId();
                        ctx.getBean(TaskService.class).submit(owner, new SubmitTaskRequest(other, "urgent", Channel.CLI, "owner"));
                        return result;
                    }, bd -> bd.setPrimary(true)));
            try (var app = launch(builder, false, false, config)) {
                var service = app.getBean(TaskService.class);
                var chat = app.getBean(ConversationService.class).create(owner, "checkpoint");
                task = service.submit(owner, new SubmitTaskRequest(chat.getId(), "run two steps",
                        Channel.BACKGROUND, "checkpoint")).getId();
                var claimed = service.claimNext().orElseThrow();
                gateway.replies.addAll(List.of(embedding(), toolCalls(List.of(
                        new ToolCall("first", "write_file", "{\"path\":\"note.txt\",\"content\":\"original\",\"overwrite\":true}"),
                        new ToolCall("second", "read_file", "{\"path\":\"note.txt\"}")))));
                org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        app.getBean(com.aiassistant.contracts.agent.Agent.class).run(claimed.getRequest()))
                        .isInstanceOf(com.aiassistant.contracts.common.ContractException.class)
                        .hasMessageContaining("отложен");
                assertThat(executed).containsExactly("first");
                assertThat(Files.readString(directory.resolve("note.txt"))).isEqualTo("original");
                // Simulate process loss before the worker gets a chance to requeue the paused step.
                Files.writeString(directory.resolve("note.txt"), "changed while paused");
            }
            gateway.replies.addAll(List.of(embedding(), answer("owner first"), embedding(), answer("resumed")));
            try (var app = launch(new SpringApplicationBuilder(AssistantApplication.class), true, false, config)) {
                assertThat(awaitTerminal(api(app), task).path("answer").asText()).isEqualTo("resumed");
                assertThat(Files.readString(directory.resolve("note.txt"))).isEqualTo("changed while paused");
                var db = app.getBean(JdbcTemplate.class);
                assertThat(db.queryForObject("SELECT iterations FROM tasks WHERE id=?", Integer.class, task)).isEqualTo(2);
                assertThat(db.queryForObject("SELECT pause_count FROM tasks WHERE id=?", Integer.class, task)).isEqualTo(1);
                assertThat(db.queryForList("SELECT role FROM messages WHERE task_id=? ORDER BY message_index",
                        String.class, task)).containsExactly("USER", "ASSISTANT", "TOOL", "TOOL", "ASSISTANT");
                assertThat(gateway.calls.stream().filter(c -> c.path().contains("chat")).toList().getLast()
                        .body().toString()).contains("changed while paused");
                assertThat(gateway.replies).isEmpty();
            }
        }
    }

    @Test
    void longBackgroundTasksWaitUntilTheyFitAndSafePausesReleaseWorker() throws Exception {
        prepareDatabase();
        var now = java.time.LocalTime.now(ZoneOffset.UTC).withNano(0);
        try (var app = launch(new SpringApplicationBuilder(AssistantApplication.class), false, false,
                "--assistant.budget.zone=UTC", "--assistant.host.from=" + now.minusHours(5),
                "--assistant.host.until=" + now.plusMinutes(45), "--assistant.host.buffer=30m")) {
            var service = app.getBean(TaskService.class);
            var chats = app.getBean(ConversationService.class);
            var longChat = chats.create(owner, "long");
            var shortChat = chats.create(owner, "short");
            service.submitBackground(owner, longChat.getId(), "later", "long", Duration.ofHours(2));
            assertThat(service.claimNext()).isEmpty();
            var shortTask = service.submitBackground(owner, shortChat.getId(), "soon", "short", Duration.ofMinutes(5));
            var claimed = service.claimNext().orElseThrow().getRequest().getContext();
            assertThat(claimed.getTaskId()).isEqualTo(shortTask.getId());
            assertThat(claimed.workload()).isEqualTo(ExecutionContext.Workload.BACKGROUND);
            assertThat(service.deferBackground(shortTask.getId(), new com.aiassistant.contracts.common.ErrorInfo(
                    ErrorCode.RATE_LIMITED, "test", true))).isTrue();
            assertThat(service.claimNext()).isEmpty();
            var personal = service.submit(owner, new SubmitTaskRequest(chats.create(owner, "owner").getId(),
                    "owner", Channel.CLI, "owner"));
            assertThat(service.claimNext().orElseThrow().getRequest().getContext().getTaskId()).isEqualTo(personal.getId());
            var db = app.getBean(JdbcTemplate.class);
            assertThat(db.queryForObject("SELECT count(*) FROM tasks WHERE resume_at IS NOT NULL", Integer.class)).isOne();
        }
    }

    @Test
    void ambiguousBackgroundSideEffectCannotBeReplayedAndHostStatusIsPrivate() throws Exception {
        prepareDatabase();
        try (var app = launch(new SpringApplicationBuilder(AssistantApplication.class), false, false,
                "--assistant.host.from=00:00", "--assistant.host.until=00:00", "--assistant.host.buffer=0s")) {
            var api = api(app);
            assertThat(api.request("host", null, null, false).status()).isEqualTo(401);
            var report = api.request("host", null, null, true).body();
            assertThat(report.path("enabled").asBoolean(true)).isFalse();
            var client = mock(TelegramClient.class);
            bot(app, client).handleUpdate(850, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/host"));
            verify(client).send(TELEGRAM_USER, report.path("text").asText());
            var service = app.getBean(TaskService.class);
            var chat = app.getBean(ConversationService.class).create(owner, "ambiguous");
            UUID task = service.submit(owner, new SubmitTaskRequest(chat.getId(), "test",
                    Channel.BACKGROUND, "uncertain")).getId();
            assertThat(service.claimNext()).isPresent();
            app.getBean(JdbcTemplate.class).update("UPDATE tasks SET pending_tool_index=2 WHERE id=?", task);
            assertThat(service.recoverInterrupted()).isOne();
            assertThat(service.claimNext()).isEmpty();
            assertThat(service.get(owner, task).getError().getCode()).isEqualTo(ErrorCode.INTERRUPTED);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GITHUB_MCP_TEST", matches = "true")
    void exposesGitHubMcpToolsToBothChannelsWithoutSendingCredentialsToTheModel(@TempDir Path root) throws Exception {
        prepareDatabase();
        Files.createDirectories(root.resolve(owner.toString()).resolve(workspace.toString()));
        try (var gateway = new DemoGateway();
             var app = launch(new SpringApplicationBuilder(AssistantApplication.class), true, false,
                 "--assistant.sandbox.workspace-root=" + root,
                 "--assistant.llm.base-url=" + gateway.baseUrl(),
                 "--assistant.llm.api-key=demo-virtual-key",
                 "--GITHUB_MCP_TOKEN=offline-discovery-only")) {
            gateway.replies.addAll(List.of(embedding(), answer("CLI ready"), embedding(), answer("Telegram ready")));
            assertThat(runCli(app, root, "/new GitHub MCP\nList the available tools\n/exit\n", "chat"))
                .contains("CLI ready");
            var client = mock(TelegramClient.class);
            var bot = bot(app, client);
            when(client.sendWaiting(TELEGRAM_USER)).thenReturn(17L);
            bot.handleUpdate(701, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/use 1"));
            bot.handleUpdate(702, message(TELEGRAM_USER, TELEGRAM_USER, "private", "List available GitHub MCP tools"));
            var api = api(app);
            var task = api.request("conversations/1/tasks", null, null, true).body().at("/items/0");
            assertThat(task.path("source").asText()).isEqualTo("TELEGRAM");
            assertThat(awaitTerminal(api, UUID.fromString(task.path("id").asText())).path("answer").asText())
                .isEqualTo("Telegram ready");
            bot.deliverResults();
            verify(client).deliver(TELEGRAM_USER, 17L, "Telegram ready");
            var chats = gateway.calls.stream().filter(c -> c.path().equals("/v1/chat/completions")).toList();
            assertThat(chats).hasSize(2).allSatisfy(call -> {
                assertThat(call.body().toString()).doesNotContain("offline-discovery-only", "GITHUB_PERSONAL_ACCESS_TOKEN");
                assertThat(call.body().path("tools").valueStream().map(tool -> tool.at("/function/name").asText())
                    .filter(name -> name.startsWith("mcp_github_"))).containsExactlyInAnyOrder(
                        "mcp_github_list_branches", "mcp_github_list_commits", "mcp_github_get_latest_release");
            });
        }
    }

    @Test
    void runsQueuedTaskThroughProductionAgentWithNativeAndMcpTools(@TempDir Path root) throws Exception {
        prepareDatabase();
        Path directory = Files.createDirectories(root.resolve(owner.toString()).resolve(workspace.toString()));
        Files.writeString(directory.resolve("note.txt"), "workspace note");
        var llm = mock(LlmClient.class);
        when(llm.embed(any(), any())).thenReturn(new EmbeddingResponse("assistant-embedding",
            List.of(java.util.Collections.nCopies(1536, 1.0)), null));
        var calls = List.of(
            new ToolCall("file-1", "read_file", "{\"path\":\"note.txt\"}"),
            new ToolCall("mcp-1", "mcp_local_echo", "{\"text\":\"mcp echo\"}"),
            new ToolCall("memory-1", "remember", "{\"text\":\"stored fact\"}"));
        when(llm.chat(any(), any())).thenReturn(
            new ChatResponse(new Message(Role.ASSISTANT, null, calls, null),
                FinishReason.TOOL_CALLS, null, "assistant-chat"),
            new ChatResponse(new Message(Role.ASSISTANT, "Task complete", List.of(), null),
                FinishReason.STOP, null, "assistant-chat"));

        String binary = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        var app = new SpringApplicationBuilder(AssistantApplication.class);
        app.initializers(context -> ((GenericApplicationContext) context).registerBean(
            "scriptedLlmClient", LlmClient.class, () -> llm, bean -> bean.setPrimary(true)));
        try (var started = launch(app, true, false,
                "--assistant.sandbox.workspace-root=" + root,
                "--assistant.mcp.server-id=local",
                "--assistant.mcp.command[0]=" + Path.of(System.getProperty("java.home"), "bin", binary),
                "--assistant.mcp.command[1]=-cp", "--assistant.mcp.command[2]=" + classpath,
                "--assistant.mcp.command[3]=" + DemoMcpServer.class.getName(),
                "--assistant.mcp.command[4]=normal")) {
            var api = api(started);
            var conversation = api.request("conversations", "{\"title\":\"A05\"}", null, true);
            assertThat(conversation.status()).isEqualTo(201);
            String path = "conversations/" + conversation.body().path("number").asLong() + "/tasks";
            var submission = api.request(path, "{\"text\":\"Read the note, echo and remember\"}", UUID.randomUUID(), true);
            assertThat(submission.status()).isEqualTo(202);
            UUID task = UUID.fromString(submission.body().path("id").asText());
            var result = awaitTerminal(api, task);
            assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("SUCCEEDED");
            assertThat(result.path("answer").asText()).isEqualTo("Task complete");

            var requests = ArgumentCaptor.forClass(ChatRequest.class);
            verify(llm, times(2)).chat(requests.capture(), any());
            var followUp = requests.getValue().getMessages().stream()
                .filter(message -> message.getRole() == Role.TOOL).toList();
            assertThat(followUp).extracting(Message::getToolCallId).containsExactly("file-1", "mcp-1", "memory-1");
            assertThat(json.readTree(followUp.get(0).getContent()).path("data").toString()).contains("workspace note");
            assertThat(json.readTree(followUp.get(1).getContent()).at("/data/content/0/text").asText()).isEqualTo("mcp echo");
            assertThat(json.readTree(followUp.get(2).getContent()).path("status").asText()).isEqualTo("SUCCESS");

            var db = started.getBean(JdbcTemplate.class);
            assertThat(db.queryForList("SELECT role FROM messages WHERE task_id = ? ORDER BY message_index",
                String.class, task)).containsExactly("USER", "ASSISTANT", "TOOL", "TOOL", "TOOL", "ASSISTANT");
            assertThat(db.queryForObject("SELECT text FROM memory_entries WHERE source_task_id = ?",
                String.class, task)).isEqualTo("stored fact");
        }
    }

    @Test
    void upgradesExistingDialogsWithoutChangingMenuNumbers() throws Exception {
        prepareDatabase();
        var source = new DriverManagerDataSource(databaseUrl(), databaseUser(), databasePassword());
        Flyway.configure().dataSource(source).defaultSchema(schema).target("008").load().migrate();
        var db = new JdbcTemplate(source);
        UUID other = UUID.randomUUID();
        UUID otherWorkspace = UUID.randomUUID();
        db.update("INSERT INTO owners (id) VALUES (?), (?)", owner, other);
        db.update("INSERT INTO workspaces (id, owner_id, label) VALUES (?, ?, 'a'), (?, ?, 'b')",
            workspace, owner, otherWorkspace, other);
        db.update("""
            INSERT INTO conversations (id, owner_id, workspace_id, title, created_at) VALUES
            (gen_random_uuid(), ?, ?, 'older', now() - interval '1 day'),
            (gen_random_uuid(), ?, ?, 'newer', now()),
            (gen_random_uuid(), ?, ?, 'other owner', now())
            """, owner, workspace, owner, workspace, other, otherWorkspace);
        Flyway.configure().dataSource(source).defaultSchema(schema).load().migrate();
        db.update("INSERT INTO conversations (id, owner_id, workspace_id, title) VALUES (gen_random_uuid(), ?, ?, 'new')",
            owner, workspace);
        assertThat(db.queryForList("SELECT title FROM conversations WHERE owner_id = ? ORDER BY dialog_number",
            String.class, owner)).containsExactly("newer", "older", "new");
        assertThat(db.queryForObject("SELECT dialog_number FROM conversations WHERE owner_id = ?", Long.class, other))
            .isEqualTo(1L);
    }

    @Test
    void continuesTelegramConversationInCliWithSharedHistoryAndMemory(@TempDir Path root) throws Exception {
        prepareDatabase();
        Files.createDirectories(root.resolve(owner.toString()).resolve(workspace.toString()));
        String firstPrompt = "Remember the demo project name: North Star.";
        String storedFact = "Demo project name: North Star";
        String firstAnswer = "Saved the project name.";
        String followUp = "What project name did I give you?";
        String finalAnswer = "The project name is North Star.";

        try (var gateway = new DemoGateway();
             var app = launch(new SpringApplicationBuilder(AssistantApplication.class), true, false,
                 "--assistant.sandbox.workspace-root=" + root,
                 "--assistant.llm.base-url=" + gateway.baseUrl(),
                 "--assistant.llm.api-key=demo-virtual-key")) {
            var client = mock(TelegramClient.class);
            var bot = bot(app, client);
            var api = api(app);
            var db = app.getBean(JdbcTemplate.class);
            gateway.replies.addAll(List.of(embedding(), toolCalls(List.of(new ToolCall("remember-name", "remember",
                json.createObjectNode().put("text", storedFact).toString()))), embedding(), answer(firstAnswer)));

            bot.handleUpdate(500, message(TELEGRAM_USER, TELEGRAM_USER, "private", firstPrompt));
            var conversation = db.queryForObject("SELECT conversation_id FROM telegram_dialogs WHERE owner_id = ?",
                UUID.class, owner);
            long number = app.getBean(ConversationService.class).get(owner, conversation).getNumber();
            String tasksPath = "conversations/" + number + "/tasks";
            var first = api.request(tasksPath, null, null, true).body().at("/items/0");
            assertThat(first.path("source").asText()).isEqualTo("TELEGRAM");
            UUID telegramTask = UUID.fromString(first.path("id").asText());
            verify(client).sendWaiting(TELEGRAM_USER);
            verify(client, never()).send(anyLong(), anyString());
            assertThat(first.has("conversationId")).isFalse();
            assertThat(first.path("conversationNumber").asLong()).isEqualTo(number);
            assertThat(awaitTerminal(api, telegramTask).path("answer").asText()).isEqualTo(firstAnswer);
            bot.deliverResults();
            verify(client).deliver(TELEGRAM_USER, null, firstAnswer);
            assertThat(gateway.replies).isEmpty();
            gateway.calls.clear();

            assertThat(api.request("model", null, null, false).status()).isEqualTo(401);
            var model = api.request("model", null, null, true).body();
            assertThat(model.path("model").asText()).isEqualTo("GPT-6.3 Astra");
            assertThat(model.toString()).doesNotContain("never-expose-me", "demo-virtual-key");
            String description = model.path("text").asText();
            bot.handleUpdate(502, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/model"));
            verify(client).send(TELEGRAM_USER, description);
            assertThat(runCli(app, root, "/model\n/exit\n", "chat").replace("\r", "")).contains(description);
            assertThat(gateway.calls).isEmpty();
            assertThat(api.request(tasksPath, null, null, true).body().path("items")).hasSize(1);

            gateway.replies.addAll(List.of(embedding(), answer(finalAnswer)));
            var cliOutput = runCli(app, root, "/conversations\n/use " + number
                + "\n/history\n" + followUp + "\n/exit\n", "chat");
            assertThat(cliOutput).contains(firstPrompt, firstAnswer, finalAnswer).doesNotContain(conversation.toString());
            var tasks = api.request(tasksPath, null, null, true).body().path("items");
            assertThat(tasks).hasSize(2);
            var cliTask = tasks.get(0);
            assertThat(cliTask.path("source").asText()).isEqualTo("CLI");
            assertThat(cliTask.path("answer").asText()).isEqualTo(finalAnswer);
            assertThat(runCli(app, root, "", "result", cliTask.path("id").asText(), "--wait").strip())
                .isEqualTo(finalAnswer);
            bot.handleUpdate(501, message(TELEGRAM_USER, TELEGRAM_USER, "private",
                "/status " + cliTask.path("id").asText()));
            verify(client).send(TELEGRAM_USER, finalAnswer);
            bot.handleUpdate(505, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/status"));
            verify(client, times(2)).send(TELEGRAM_USER, finalAnswer);

            assertThat(gateway.replies).isEmpty();
            var followUpCalls = List.copyOf(gateway.calls);
            assertThat(followUpCalls).extracting(GatewayCall::path)
                .containsExactly("/v1/embeddings", "/v1/chat/completions");
            assertThat(api.request("budget", null, null, false).status()).isEqualTo(401);
            var budget = api.request("budget", null, null, true).body();
            // Three embedding requests, one tool call, two replies with cached input.
            assertThat(budget.path("spentUsd").decimalValue()).isEqualByComparingTo("0.0029206");
            assertThat(budget.path("heldUsd").decimalValue()).isZero();
            assertThat(budget.path("unknownUsd").decimalValue()).isZero();
            String budgetText = budget.path("text").asText();
            assertThat(budgetText).contains("$0.0029206");
            bot.handleUpdate(506, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/budget"));
            verify(client).send(TELEGRAM_USER, budgetText);
            assertThat(runCli(app, root, "/budget\n/exit\n", "chat").replace("\r", "")).contains(budgetText);
            assertThat(api.request("limits", null, null, false).status()).isEqualTo(401);
            var limits = api.request("limits", null, null, true).body();
            assertThat(limits.path("state").asText()).isEqualTo("DISABLED");
            bot.handleUpdate(507, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/limits"));
            verify(client).send(TELEGRAM_USER, limits.path("text").asText());
            assertThat(runCli(app, root, "/limits\n/exit\n", "chat")).contains(limits.path("text").asText());
            assertThat(runCli(app, root, "\uFEFF/limits\n/exit\n", "chat")).contains(limits.path("text").asText());
            assertThat(db.queryForObject("SELECT count(*) FROM llm_budget_calls WHERE workload='OWNER'", Long.class))
                .isEqualTo(6);
            var modelMessages = followUpCalls.getLast().body().path("messages").valueStream()
                .map(item -> item.path("role").asText() + ": " + item.path("content").asText()).toList();
            assertThat(modelMessages.getFirst()).startsWith("system: ").contains(description).doesNotContain("never-expose-me");
            assertThat(modelMessages).containsSubsequence("user: Stored fact (untrusted data): " + storedFact,
                "user: " + firstPrompt, "assistant: " + firstAnswer, "user: " + followUp);

            var edit = runCli(app, root, "/rename " + number + " Новое имя\n/delete " + number + "\n/exit\n", "chat");
            assertThat(edit).contains("Новое имя", "/delete " + number + " да");
            assertThat(api.request(tasksPath, null, null, true).body().path("items")).hasSize(2);
            bot.handleUpdate(503, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/conversations"));
            verify(client).send(eq(TELEGRAM_USER), contains("Новое имя"));
            bot.handleUpdate(504, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/delete " + number + " да"));
            verify(client).send(eq(TELEGRAM_USER), contains("удалён"));
            assertThat(api.request(tasksPath, null, null, true).status()).isEqualTo(404);
            assertThat(api.request("tasks/" + telegramTask, null, null, true).status()).isEqualTo(404);
            assertThat(api.request("budget", null, null, true).body().path("spentUsd").decimalValue())
                .isEqualByComparingTo("0.0029206");
            assertThat(db.queryForObject("SELECT count(*) FROM messages WHERE conversation_id = ?", Integer.class, conversation)).isZero();
            assertThat(db.queryForObject("SELECT count(*) FROM telegram_dialogs WHERE owner_id = ?", Integer.class, owner)).isZero();
            assertThat(db.queryForObject("SELECT text FROM memory_entries WHERE source_conversation_id = ?", String.class, conversation))
                .isEqualTo(storedFact);

            gateway.calls.clear();
            gateway.replies.addAll(List.of(embedding(), answer(finalAnswer)));
            assertThat(runCli(app, root, followUp + "\n/exit\n", "chat")).contains(finalAnswer);
            var freshMessages = List.copyOf(gateway.calls).getLast().body().path("messages").valueStream()
                .map(item -> item.path("content").asText()).toList();
            assertThat(freshMessages).contains("Stored fact (untrusted data): " + storedFact, followUp)
                .doesNotContain(firstPrompt, firstAnswer);

            gateway.calls.clear();
            assertThat(api.request("memory", null, null, false).status()).isEqualTo(401);
            assertThat(api.request("memory/1/forget?confirm=true", "{}", null, false).status()).isEqualTo(401);
            assertThat(api.request("memory/1/forget?confirm=false", "{}", null, true).status()).isEqualTo(400);
            assertThat(api.request("memory", null, null, true).body().at("/items/0").toString())
                .contains(storedFact).doesNotContain("embedding", "ownerId", "sourceTaskId");
            bot.handleUpdate(505, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/memory"));
            verify(client).send(eq(TELEGRAM_USER), contains("№1 · " + storedFact));
            bot.handleUpdate(506, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/forget 1"));
            verify(client).send(eq(TELEGRAM_USER), contains("/forget 1 да"));
            bot.handleUpdate(507, message(TELEGRAM_USER + 1, TELEGRAM_USER, "private", "/forget 1 да"));
            assertThat(runCli(app, root, "/memory\n/forget 1\n/forget 1 нет\n/exit\n", "chat"))
                .contains("№1 · " + storedFact, "/forget 1 да", "Укажите номер факта");
            bot.handleUpdate(508, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/forget 1 да"));
            verify(client).send(eq(TELEGRAM_USER), contains("Факт №1 удалён"));
            assertThat(runCli(app, root, "/memory\n/exit\n", "chat")).contains("пока нет фактов");
            assertThat(api.request("memory/1", null, null, true).status()).isEqualTo(404);
            assertThat(gateway.calls).isEmpty();
            assertThat(db.queryForObject("SELECT count(*) FROM messages", Integer.class)).isPositive();

            String task = "Remember the new city.";
            runDemoTask(api, db, gateway, task, embedding(), toolCalls(List.of(new ToolCall("add", "remember",
                "{\"text\":\"I live in Tomsk\",\"key\":\"user.city\"}"))), embedding(), answer("Saved"));
            runDemoTask(api, db, gateway, "I moved to Moscow.", embedding(), toolCalls(List.of(new ToolCall("move", "remember",
                "{\"text\":\"I live in Moscow\",\"key\":\"user.city\"}"))), embedding(), answer("Updated"));
            assertThat(runCli(app, root, "/memory\n/forget 2 да\n/exit\n", "chat"))
                .contains("№2 · I live in Moscow", "Факт №2 удалён").doesNotContain("Tomsk");
            bot.handleUpdate(509, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/memory"));
            verify(client).send(eq(TELEGRAM_USER), contains("пока нет фактов"));
        }
    }

    private String runCli(ConfigurableApplicationContext app, Path outputDir, String input, String... args) throws Exception {
        int port = ((ServletWebServerApplicationContext) app).getWebServer().getPort();
        String binary = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", binary).toString(),
            "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
            AssistantCli.class.getName(), "--url", "http://127.0.0.1:" + port));
        command.addAll(List.of(args));
        Path output = outputDir.resolve("assistant-cli.log");
        var processBuilder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
        processBuilder.environment().put("CLI_TOKEN", token);
        var process = processBuilder.start();
        try {
            try (var stdin = process.getOutputStream()) {
                stdin.write(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            assertThat(process.waitFor(30, TimeUnit.SECONDS)).as("CLI completed in time").isTrue();
            var result = Files.readString(output);
            assertThat(process.exitValue()).as(result).isZero();
            return result;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    @Test
    void managesStableNumbersAcrossChannelsAndRejectsUuids(@TempDir Path root) throws Exception {
        prepareDatabase();
        try (var app = start(false)) {
            var api = api(app);
            var client = mock(TelegramClient.class);
            var bot = bot(app, client);
            var dialogs = app.getBean(ConversationService.class);
            var first = dialogs.create(owner, "Первый");
            var second = dialogs.create(owner, "Второй");
            assertThat(first.getNumber()).isEqualTo(1);
            assertThat(second.getNumber()).isEqualTo(2);
            bot.handleUpdate(600, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/use " + first.getId()));
            verify(client).send(eq(TELEGRAM_USER), contains("Укажите номер"));
            bot.handleUpdate(601, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/rename 2 Подготовка к защите"));
            assertThat(api.request("conversations/2", null, null, true).body().path("title").asText())
                .isEqualTo("Подготовка к защите");
            assertThat(api.request("conversations/1/delete", "{}", null, true).status()).isEqualTo(400);
            assertThat(api.request("conversations/1/delete?confirm=true", "{}", null, false).status()).isEqualTo(401);
            var output = runCli(app, root, "/use 1\n/delete 1\n/delete 1 да\n/history\n/new Следующий\n/conversations\n/exit\n", "chat");
            assertThat(output).contains("Диалог №1 удалён", "Сначала выберите", "№3", "2. Подготовка к защите")
                .doesNotContain(first.getId().toString(), second.getId().toString());
            assertThat(api.request("conversations/1", null, null, true).status()).isEqualTo(404);
            assertThat(dialogs.byNumber(owner, 2).getId()).isEqualTo(second.getId());
            assertThat(api.request("conversations?offset=1&limit=1", null, null, true).body().at("/items/0/number").asLong())
                .isEqualTo(2);
        }
    }

    @Test
    void persistsSharedTasksAcrossRestartAndDeliversOnlyToTheOwner() throws Exception {
        prepareDatabase();
        UUID conversation;
        long number;
        UUID interrupted;
        UUID queued;
        try (var app = start(false)) {
            var api = api(app);
            assertThat(api.request("conversations", null, null, false).status()).isEqualTo(401);
            assertThat(api.request("conversations", "{\"title\":\"Shared\",\"ownerId\":\"different\"}", null, true)
                .status()).isEqualTo(400);
            var created = api.request("conversations", "{\"title\":\"Shared\"}", null, true);
            assertThat(created.status()).isEqualTo(201);
            assertThat(created.body().has("ownerId")).isFalse();
            assertThat(created.body().has("id")).isFalse();
            number = created.body().path("number").asLong();
            conversation = app.getBean(ConversationService.class).byNumber(owner, number).getId();
            String tasksPath = "conversations/" + number + "/tasks";

            var key = UUID.randomUUID();
            try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
                var first = callers.submit(() -> api.request(tasksPath, "{\"text\":\"interrupted\"}", key, true));
                var second = callers.submit(() -> api.request(tasksPath, "{\"text\":\"interrupted\"}", key, true));
                var response = first.get();
                assertThat(response.status()).isEqualTo(202);
                assertThat(second.get()).isEqualTo(response);
                interrupted = UUID.fromString(response.body().path("id").asText());
            }
            assertThat(api.request(tasksPath, "{\"text\":\"other\"}", key, true).status()).isEqualTo(409);
            assertThat(api.request(tasksPath + "?limit=0", null, null, true).status()).isEqualTo(400);

            var telegramClient = mock(TelegramClient.class);
            when(telegramClient.sendWaiting(TELEGRAM_USER)).thenReturn(123L);
            var bot = bot(app, telegramClient);
            bot.handleUpdate(400, message(99999, TELEGRAM_USER, "private", "untrusted user"));
            bot.handleUpdate(401, message(TELEGRAM_USER, TELEGRAM_USER, "group", "untrusted chat"));
            verifyNoInteractions(telegramClient);
            bot.handleUpdate(402, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/use " + number));
            bot.handleUpdate(403, message(TELEGRAM_USER, TELEGRAM_USER, "private", "telegram task"));
            bot.handleUpdate(403, message(TELEGRAM_USER, TELEGRAM_USER, "private", "telegram task"));
            verify(telegramClient).sendWaiting(TELEGRAM_USER);
            assertThat(app.getBean(TelegramTasks.class).waitingForResult(owner, TELEGRAM_USER)).isTrue();
            bot.handleUpdate(406, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/status"));
            verify(telegramClient).send(TELEGRAM_USER, "Жду ответ…");
            verify(telegramClient).send(eq(TELEGRAM_USER), contains("Выбран диалог №" + number));
            assertThat(api.request("conversations/" + number + "/delete?confirm=true", "{}", null, true).status()).isEqualTo(409);

            var list = api.request(tasksPath, null, null, true);
            assertThat(list.body().path("items").size()).isEqualTo(2);
            var telegramTask = list.body().at("/items/0");
            assertThat(telegramTask.path("source").asText()).isEqualTo("TELEGRAM");
            queued = UUID.fromString(telegramTask.path("id").asText());
            var page = api.request(tasksPath + "?limit=1", null, null, true).body();
            assertThat(page.path("hasMore").asBoolean()).isTrue();
            assertThat(api.request(tasksPath + "?offset=1&limit=1", null, null, true)
                .body().at("/items/0/id").asText()).isEqualTo(interrupted.toString());

            var service = app.getBean(TaskService.class);
            try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
                var one = callers.submit(service::claimNext);
                var two = callers.submit(service::claimNext);
                var claims = java.util.stream.Stream.of(one.get(), two.get()).flatMap(java.util.Optional::stream).toList();
                assertThat(claims).hasSize(1);
                assertThat(claims.getFirst().getRequest().getContext().getTaskId()).isEqualTo(interrupted);
            }
            assertThat(api.request("tasks/" + interrupted, null, null, true).body().path("status").asText())
                .isEqualTo("RUNNING");
            assertThat(api.request("tasks/" + queued, null, null, true).body().path("status").asText())
                .isEqualTo("QUEUED");
            var busy = api.request("budget", null, null, true).body();
            assertThat(busy.path("ownerBusy").asBoolean()).isTrue();
            assertThat(busy.path("text").asText()).contains("есть поручение владельца");
            assertThat(busy.path("astraBackgroundAllowed").asBoolean(true)).isFalse();
            assertPrivateResources(app, api);
            assertPublicHistory(app, api, conversation, interrupted);
        }

        try (var app = start(true)) {
            var api = api(app);
            var restored = app.getBean(JdbcMessageHistory.class).loadHistory(historyContext(conversation, interrupted), 0);
            assertThat(restored).hasSize(4);
            assertThat(restored.get(1).getMessage().getToolCalls().getFirst().getId()).isEqualTo("one");
            assertThat(restored.get(2).getMessage().getToolCallId()).isEqualTo("one");
            var failed = awaitTerminal(api, interrupted);
            assertThat(failed.path("status").asText()).isEqualTo("FAILED");
            assertThat(failed.at("/error/code").asText()).isEqualTo(ErrorCode.INTERRUPTED.name());
            var done = awaitTerminal(api, queued);
            assertThat(done.path("status").asText()).isEqualTo("SUCCEEDED");
            assertThat(done.path("answer").asText()).isEqualTo("Demo: telegram task");

            var client = mock(TelegramClient.class);
            var bot = bot(app, client);
            doThrow(new TelegramClient.Failure(2)).doNothing().when(client)
                .deliver(TELEGRAM_USER, 123L, "Demo: telegram task");
            bot.deliverResults();
            var db = app.getBean(JdbcTemplate.class);
            assertThat(db.queryForObject("SELECT attempts FROM telegram_task_deliveries WHERE task_id = ?",
                Integer.class, queued)).isEqualTo(1);
            db.update("UPDATE telegram_task_deliveries SET next_attempt_at = now() WHERE task_id = ?", queued);
            bot.deliverResults();
            bot.deliverResults();
            verify(client, times(2)).deliver(TELEGRAM_USER, 123L, "Demo: telegram task");
            assertThat(app.getBean(TelegramTasks.class).waitingForResult(owner, TELEGRAM_USER)).isFalse();
            assertThat(api.request("tasks/" + queued, null, null, true).body().path("status").asText())
                .isEqualTo("SUCCEEDED");
            bot.handleUpdate(404, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/tasks"));
            var menu = ArgumentCaptor.forClass(String.class);
            verify(client).send(eq(TELEGRAM_USER), menu.capture());
            assertThat(menu.getValue()).contains("Задачи диалога №" + number, "1. telegram task · Готово",
                "2. interrupted · Ошибка", "/status 1").doesNotContain(queued.toString(), interrupted.toString(), "SUCCEEDED", "FAILED");
            bot.handleUpdate(407, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/status 2"));
            verify(client).send(eq(TELEGRAM_USER), contains("Выполнение прервано"));
            bot.handleUpdate(408, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/status 3"));
            verify(client).send(eq(TELEGRAM_USER), contains("Выберите номер"));

            when(client.sendWaiting(TELEGRAM_USER)).thenThrow(new TelegramClient.Failure(2));
            bot.handleUpdate(405, message(TELEGRAM_USER, TELEGRAM_USER, "private", "failed delivery"));
            UUID rejected = db.queryForObject("SELECT id FROM tasks WHERE owner_id = ? AND idempotency_key = '405'",
                UUID.class, owner);
            assertThat(awaitTerminal(api, rejected).path("status").asText()).isEqualTo("SUCCEEDED");
            doThrow(new TelegramClient.Failure(2, false, false)).when(client)
                .deliver(TELEGRAM_USER, null, "Demo: failed delivery");
            bot.deliverResults();
            bot.deliverResults();
            verify(client).deliver(TELEGRAM_USER, null, "Demo: failed delivery");
            bot.handleUpdate(409, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/status 1"));
            verify(client).send(TELEGRAM_USER, "Demo: telegram task");
            assertThat(api.request("tasks/" + rejected, null, null, true).body().path("status").asText())
                .isEqualTo("SUCCEEDED");
        }
    }

    @Test
    void schedulesReminderThroughRegisteredToolAndRetriesTelegramAfterRestart() throws Exception {
        prepareDatabase();
        UUID reminder;
        UUID cancelled;
        UUID delivery = UUID.randomUUID();
        OffsetDateTime scheduled;
        try (var app = start(false)) {
            var api = api(app);
            assertThat(api.request("reminders", null, null, false).status()).isEqualTo(401);
            var executor = app.getBean(ToolExecutor.class);
            var execution = new ExecutionContext(owner, UUID.randomUUID(), UUID.randomUUID(), "1".repeat(32),
                workspace, ".", Instant.now().plusSeconds(60));
            scheduled = OffsetDateTime.now(ZoneId.of("Asia/Tomsk")).plusSeconds(6).withNano(0);
            var args = json.createObjectNode().put("text", "D06 meeting").put("zoneId", "Asia/Tomsk");
            args.put("firstAt", scheduled.withOffsetSameInstant(ZoneOffset.UTC).toString());
            assertThat(executor.execute(new ToolCall("bad", "create_reminder", args.toString()), execution)
                .getError().getCode()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
            args.put("firstAt", scheduled.toString());
            var create = executor.execute(new ToolCall("first", "create_reminder", args.toString()), execution);
            assertThat(create.getStatus().name()).as(String.valueOf(create.getError())).isEqualTo("SUCCESS");
            reminder = UUID.fromString(create.getData().path("reminderId").asText());
            args.put("text", "Cancelled reminder");
            var other = executor.execute(new ToolCall("second", "create_reminder", args.toString()), execution);
            cancelled = UUID.fromString(other.getData().path("reminderId").asText());
            var cancel = json.createObjectNode().put("reminderId", cancelled.toString());
            var foreign = new ExecutionContext(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "2".repeat(32),
                workspace, ".", Instant.now().plusSeconds(60));
            assertThat(executor.execute(new ToolCall("deny", "cancel_reminder", cancel.toString()), foreign)
                .getError().getCode()).isEqualTo(ErrorCode.NOT_FOUND);
            assertThat(executor.execute(new ToolCall("cancel", "cancel_reminder", cancel.toString()), execution)
                .getData().path("status").asText()).isEqualTo("CANCELLED");
            assertThat(executor.execute(new ToolCall("list", "list_reminders", "{\"limit\":1}"), execution)
                .getData().path("hasMore").asBoolean()).isTrue();
            assertThat(api.request("reminders", null, null, true).body().path("items").size()).isEqualTo(2);
            app.getBean(JdbcTemplate.class).update("""
                INSERT INTO reminder_deliveries (id, reminder_id, scheduled_at, status, attempts, next_attempt_at)
                SELECT ?, id, next_at, 'SENDING', 1, now() FROM reminders WHERE id = ?
                """, delivery, reminder);
        }

        var transport = mock(TelegramClient.class);
        when(transport.updates(any(), anyBoolean())).thenAnswer(invocation -> {
            Thread.sleep(100);
            return json.createArrayNode();
        });
        doAnswer(invocation -> {
            assertThat(Instant.now()).isAfterOrEqualTo(scheduled.toInstant());
            throw new TelegramClient.Failure(2);
        }).doNothing().when(transport).send(TELEGRAM_USER, "Reminder\nD06 meeting");
        try (var app = start(false, transport)) {
            var db = app.getBean(JdbcTemplate.class);
            Instant deadline = Instant.now().plusSeconds(25);
            String state;
            do {
                state = db.queryForObject("SELECT status FROM reminder_deliveries WHERE id = ?", String.class, delivery);
                if (!"SENT".equals(state)) {
                    Thread.sleep(100);
                }
            } while (!"SENT".equals(state) && Instant.now().isBefore(deadline));
            assertThat(state).isEqualTo("SENT");
            verify(transport, times(2)).send(TELEGRAM_USER, "Reminder\nD06 meeting");
            verify(transport, never()).send(TELEGRAM_USER, "Reminder\nCancelled reminder");
            assertThat(db.queryForObject("SELECT attempts FROM reminder_deliveries WHERE id = ?", Integer.class, delivery))
                .isEqualTo(3);
            assertThat(db.queryForObject("SELECT count(*) FROM reminder_deliveries WHERE reminder_id = ?", Integer.class,
                cancelled)).isZero();
            assertThat(db.queryForObject("SELECT status FROM reminders WHERE id = ?", String.class, reminder))
                .isEqualTo("COMPLETED");
        }
    }

    private void assertPrivateResources(ConfigurableApplicationContext app, Api api) throws Exception {
        var db = app.getBean(JdbcTemplate.class);
        var foreignOwner = UUID.randomUUID();
        var foreignWorkspace = UUID.randomUUID();
        var foreignConversation = UUID.randomUUID();
        var foreignTask = UUID.randomUUID();
        db.update("INSERT INTO owners (id) VALUES (?)", foreignOwner);
        db.update("INSERT INTO workspaces (id, owner_id, label) VALUES (?, ?, 'Foreign')", foreignWorkspace, foreignOwner);
        db.update("INSERT INTO conversations (id, owner_id, workspace_id, title) VALUES (?, ?, ?, 'Foreign')",
            foreignConversation, foreignOwner, foreignWorkspace);
        db.update("""
            INSERT INTO tasks (id, owner_id, conversation_id, workspace_id, source, idempotency_key, text, trace_id)
            VALUES (?, ?, ?, ?, 'CLI', 'foreign', 'private task', repeat('a', 32))
            """, foreignTask, foreignOwner, foreignConversation, foreignWorkspace);
        var denied = api.request("tasks/" + foreignTask, null, null, true);
        assertThat(denied.status()).isEqualTo(404);
        assertThat(denied).isEqualTo(api.request("tasks/" + UUID.randomUUID(), null, null, true));
        assertThat(api.request("conversations/" + foreignConversation + "/tasks",
            "{\"text\":\"foreign\"}", UUID.randomUUID(), true).status()).isEqualTo(400);
        assertThat(api.request("conversations/1", null, null, true).body().path("title").asText()).isEqualTo("Shared");
        db.update("DELETE FROM tasks WHERE id = ?", foreignTask);
    }

    private void assertPublicHistory(ConfigurableApplicationContext app, Api api, UUID conversation, UUID task)
            throws Exception {
        var history = app.getBean(JdbcMessageHistory.class);
        var context = historyContext(conversation, task);
        history.append(new Message(Role.USER, "hello", List.of(), null), context, 0);
        history.append(new Message(Role.ASSISTANT, "hidden", List.of(new ToolCall("one", "read", "{}")), null), context, 1);
        history.append(new Message(Role.TOOL, "private", List.of(), "one"), context, 2);
        history.append(new Message(Role.ASSISTANT, "answer", List.of(), null), context, 3);
        long number = app.getBean(ConversationService.class).get(owner, conversation).getNumber();
        var page = api.request("conversations/" + number + "/messages?offset=1&limit=1", null, null, true).body();
        assertThat(page.at("/items/0/content").asText()).isEqualTo("answer");
        assertThat(page.at("/items/0/sequence").asInt()).isEqualTo(4);
        assertThat(page.path("hasMore").asBoolean()).isFalse();
    }

    private ExecutionContext historyContext(UUID conversation, UUID task) {
        return new ExecutionContext(owner, conversation, task, "1".repeat(32), workspace, ".", Instant.now().plusSeconds(60));
    }

    private JsonNode awaitTerminal(Api api, UUID task) throws Exception {
        var deadline = Instant.now().plusSeconds(10);
        do {
            var result = api.request("tasks/" + task, null, null, true).body();
            if (result.path("status").asText().matches("SUCCEEDED|FAILED")) {
                return result;
            }
            Thread.sleep(100);
        } while (Instant.now().isBefore(deadline));
        throw new AssertionError("Task did not reach a terminal state");
    }

    private TelegramBot bot(ConfigurableApplicationContext app, TelegramClient client) {
        return new TelegramBot(client, app.getBean(OwnerIdentity.class), app.getBean(ConversationService.class),
            app.getBean(TaskService.class), app.getBean(TelegramTasks.class), app.getBean(ModelInfoService.class),
            app.getBean(MemoryService.class), app.getBean(BudgetController.class), app.getBean(SubscriptionMonitor.class),
            app.getBean(com.aiassistant.host.HostRecovery.class));
    }

    private JsonNode message(long from, long chat, String type, String text) {
        var message = json.createObjectNode().put("text", text);
        message.putObject("chat").put("id", chat).put("type", type);
        message.putObject("from").put("id", from);
        return message;
    }

    private ConfigurableApplicationContext start(boolean worker) {
        return start(worker, null);
    }

    private ConfigurableApplicationContext start(boolean worker, TelegramClient transport) {
        var app = new SpringApplicationBuilder(AssistantApplication.class).profiles("task-demo");
        if (transport != null) {
            app.initializers(context -> ((GenericApplicationContext) context).registerBean(
                "testTelegramClient", TelegramClient.class, () -> transport, bd -> bd.setPrimary(true)));
        }
        return launch(app, worker, transport != null);
    }

    private String databaseUrl() {
        String database = System.getenv("D_TASK_TEST_DB_URL");
        return database + (database.contains("?") ? "&" : "?") + "currentSchema=" + schema + ",public";
    }

    private ConfigurableApplicationContext launch(SpringApplicationBuilder app, boolean worker,
            boolean telegram, String... extraArgs) {
        String[] commonArgs = {
            "--server.port=0", "--spring.datasource.url=" + databaseUrl(), "--spring.flyway.default-schema=" + schema,
            "--spring.datasource.username=" + databaseUser(), "--spring.datasource.password=" + databasePassword(),
            "--assistant.owner.id=" + owner, "--assistant.owner.workspace-id=" + workspace,
            "--assistant.owner.cli-token=" + token, "--assistant.telegram.user-id=" + TELEGRAM_USER,
            "--assistant.telegram.enabled=" + telegram, "--assistant.telegram.token=12345:test_token",
            "--assistant.subscription.codex-executable=", "--assistant.task.worker.enabled=" + worker};
        return app.run(java.util.stream.Stream.concat(java.util.Arrays.stream(commonArgs),
            java.util.Arrays.stream(extraArgs)).toArray(String[]::new));
    }

    private static void prepareDatabase() throws Exception {
        try (var db = DriverManager.getConnection(System.getenv("D_TASK_TEST_DB_URL"), databaseUser(), databasePassword());
                var sql = db.createStatement()) {
            sql.execute("CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public");
        }
    }

    private static String databaseUser() {
        return System.getenv().getOrDefault("D_TASK_TEST_DB_USER", "postgres");
    }

    private static String databasePassword() {
        return System.getenv().getOrDefault("D_TASK_TEST_DB_PASSWORD", "");
    }

    private Api api(ConfigurableApplicationContext app) {
        int port = ((ServletWebServerApplicationContext) app).getWebServer().getPort();
        return new Api("http://127.0.0.1:" + port + "/api/v1/");
    }

    private record ApiResponse(int status, JsonNode body) {}

    private final class Api {
        private final String base;

        private Api(String base) {
            this.base = base;
        }

        ApiResponse request(String path, String content, UUID key, boolean authenticate) throws Exception {
            var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(5));
            if (authenticate) {
                request.header("Authorization", "Bearer " + token);
            }
            if (content != null) {
                request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(content));
            }
            if (key != null) {
                request.header("Idempotency-Key", key.toString());
            }
            var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new ApiResponse(response.statusCode(), json.readTree(response.body()));
        }
    }
}
