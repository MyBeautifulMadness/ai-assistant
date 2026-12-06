package com.aiassistant.interfaces.telegram;

import com.aiassistant.AssistantApplication;
import com.aiassistant.config.OwnerIdentity;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.ToolCall;
import com.aiassistant.contracts.llm.Message;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.memory.JdbcMessageHistory;
import java.util.List;
import com.aiassistant.contracts.memory.ConversationService;
import com.aiassistant.contracts.task.TaskService;
import com.aiassistant.contracts.tool.ToolExecutor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.Executors;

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
    void persistsSharedTasksAcrossRestartAndDeliversOnlyToTheOwner() throws Exception {
        prepareDatabase();
        UUID conversation;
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
            conversation = UUID.fromString(created.body().path("id").asText());
            String tasksPath = "conversations/" + conversation + "/tasks";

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
            var bot = bot(app, telegramClient);
            bot.handleUpdate(400, message(99999, TELEGRAM_USER, "private", "untrusted user"));
            bot.handleUpdate(401, message(TELEGRAM_USER, TELEGRAM_USER, "group", "untrusted chat"));
            verifyNoInteractions(telegramClient);
            bot.handleUpdate(402, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/use " + conversation));
            bot.handleUpdate(403, message(TELEGRAM_USER, TELEGRAM_USER, "private", "telegram task"));
            bot.handleUpdate(403, message(TELEGRAM_USER, TELEGRAM_USER, "private", "telegram task"));
            verify(telegramClient, times(2)).send(eq(TELEGRAM_USER), contains("QUEUED"));
            verify(telegramClient).send(eq(TELEGRAM_USER), contains("Selected " + conversation));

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
                .send(eq(TELEGRAM_USER), contains("Demo: telegram task"));
            bot.deliverResults();
            var db = app.getBean(JdbcTemplate.class);
            assertThat(db.queryForObject("SELECT attempts FROM telegram_task_deliveries WHERE task_id = ?",
                Integer.class, queued)).isEqualTo(1);
            db.update("UPDATE telegram_task_deliveries SET next_attempt_at = now() WHERE task_id = ?", queued);
            bot.deliverResults();
            bot.deliverResults();
            verify(client, times(2)).send(eq(TELEGRAM_USER), contains("Demo: telegram task"));
            assertThat(api.request("tasks/" + queued, null, null, true).body().path("status").asText())
                .isEqualTo("SUCCEEDED");
            bot.handleUpdate(404, message(TELEGRAM_USER, TELEGRAM_USER, "private", "/tasks"));
            verify(client).send(eq(TELEGRAM_USER), contains("Tasks in " + conversation));

            bot.handleUpdate(405, message(TELEGRAM_USER, TELEGRAM_USER, "private", "failed delivery"));
            UUID rejected = db.queryForObject("SELECT id FROM tasks WHERE owner_id = ? AND idempotency_key = '405'",
                UUID.class, owner);
            assertThat(awaitTerminal(api, rejected).path("status").asText()).isEqualTo("SUCCEEDED");
            doThrow(new TelegramClient.Failure(2, false, false)).when(client)
                .send(eq(TELEGRAM_USER), contains("Demo: failed delivery"));
            bot.deliverResults();
            bot.deliverResults();
            verify(client).send(eq(TELEGRAM_USER), contains("Demo: failed delivery"));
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
        when(transport.updates(any())).thenAnswer(invocation -> {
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
            "{\"text\":\"foreign\"}", UUID.randomUUID(), true).status()).isEqualTo(404);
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
        var page = api.request("conversations/" + conversation + "/messages?offset=1&limit=1", null, null, true).body();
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
            app.getBean(TaskService.class), app.getBean(TelegramTasks.class));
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
        String database = System.getenv("D_TASK_TEST_DB_URL");
        String url = database + (database.contains("?") ? "&" : "?") + "currentSchema=" + schema + ",public";
        var app = new SpringApplicationBuilder(AssistantApplication.class).profiles("task-demo");
        if (transport != null) {
            app.initializers(context -> ((GenericApplicationContext) context).registerBean(
                "testTelegramClient", TelegramClient.class, () -> transport, bd -> bd.setPrimary(true)));
        }
        return app.run(
            "--server.port=0", "--spring.datasource.url=" + url, "--spring.flyway.default-schema=" + schema,
            "--spring.datasource.username=" + databaseUser(), "--spring.datasource.password=" + databasePassword(),
            "--assistant.owner.id=" + owner, "--assistant.owner.workspace-id=" + workspace,
            "--assistant.owner.cli-token=" + token, "--assistant.telegram.user-id=" + TELEGRAM_USER,
            "--assistant.telegram.enabled=" + (transport != null), "--assistant.telegram.token=12345:test_token",
            "--assistant.task.worker.enabled=" + worker);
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
