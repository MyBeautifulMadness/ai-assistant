package com.aiassistant.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class AssistantCliTest {
    private static final String TOKEN = "temporary-cli-test-authentication-token";
    private final StringWriter stdout = new StringWriter();
    private final StringWriter stderr = new StringWriter();
    private HttpServer server;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void exportCreatesSeparateCopiesAndOnlyUsesLocalNames(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root)
            throws Exception {
        var files = new ObjectMapper().createObjectNode().put("markdown", "# План").put("diagram", "flowchart TD");
        var graph = files.putObject("graph").put("title", "C# <script>").put("base", "a".repeat(40));
        graph.putArray("steps").add("Измерить 70%").add("Выполнить тест");
        graph.putArray("checks").addObject().put("number", 1).put("step", 2)
                .put("criterion", "Код выхода").put("test", "</details><img>").put("expected", "Отказ");
        InteractiveChat.Api api = (path, body, key) -> {
            assertThat(path).isEqualTo("project/issues/4/artifacts");
            return files;
        };
        assertThat(AssistantCli.export(api, "../4", root)).contains("Укажите номер");
        assertThat(AssistantCli.export(api, "4", root)).contains("сохранены");
        assertThat(AssistantCli.export(api, "4", root)).contains("сохранены");
        try (var dirs = java.nio.file.Files.list(root)) {
            assertThat(dirs.toList()).hasSize(2).allSatisfy(folder -> {
                assertThat(folder.resolve("analysis.md")).hasContent("# План");
                assertThat(folder.resolve("diagram.mmd")).hasContent("flowchart TD");
                assertThat(folder.resolve("diagram.html")).content(java.nio.charset.StandardCharsets.UTF_8)
                        .contains("C# &lt;script&gt;", "70%", "id=\"k1\"", "href=\"#k1\"", "Отказ")
                        .doesNotContain("<script>", "<img>");
            });
        }
    }

    @Test
    void projectCommandsUseOwnerEndpointInChatAndAsStandaloneCommands() {
        var sent = new CopyOnWriteArrayList<String>();
        var mapper = new ObjectMapper();
        server.createContext("/api/v1/project/command", exchange -> {
            if (!("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                reply(exchange, 401, "{}");
                return;
            }
            sent.add(mapper.readTree(exchange.getRequestBody()).path("command").asText());
            reply(exchange, 200, "{\"text\":\"Состояние проекта\"}");
        });
        var commands = java.util.List.of("/project", "/devlog", "/devlog 2026-12-30", "/backlog", "/backlog 2", "/issue 4", "/approve 1-5",
                "/approve 1-5 123456", "/reject 4", "/pause", "/resume", "/sync", "/progress", "/progress 1",
                "/ideas", "/ideas 2", "/idea 1", "/accept 1", "/accept 1 123456", "/decline 1", "/decline 1 654321",
                "/refocus 1 scripts/a.py", "/refocus 1 scripts/a.py 123456",
                "/questions", "/questions 1", "/answer 7 мой ответ", "/analysis 1", "/analysis 1 2", "/diagram 1",
                "/review 1", "/codereview 1", "/codereview 1 2", "/pr 1", "/changes 1", "/rereview 1", "/rereview 1 123456", "/revise 1", "/revise 1 4", "/revise 1 4 123456");
        assertThat(chat("/help\n" + String.join("\n", commands) + "\n/exit\n")).isZero();
        assertThat(sent).containsExactlyElementsOf(commands);
        sent.clear();
        for (String command : commands) assertThat(chat("", command.substring(1).split(" "))).isZero();
        assertThat(sent).containsExactlyElementsOf(commands);
        assertThat(stdout.toString()).contains("/approve", "Состояние проекта").doesNotContain(TOKEN);
        assertThat(stderr.toString()).isEmpty();
    }

    @Test
    void defaultCommandKeepsConversationAndShowsAnswersWithoutJson() {
        var dialog = 14;
        var task = UUID.randomUUID();
        var keys = new CopyOnWriteArrayList<String>();
        var texts = new CopyOnWriteArrayList<String>();
        var created = new CopyOnWriteArrayList<String>();
        var mapper = new ObjectMapper();
        server.createContext("/api/v1/conversations", exchange -> {
            created.add(mapper.readTree(exchange.getRequestBody()).path("title").asText());
            reply(exchange, 201, "{\"number\":14,\"title\":\"CLI\"}");
        });
        server.createContext("/api/v1/conversations/" + dialog + "/tasks", exchange -> {
            keys.add(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            texts.add(mapper.readTree(exchange.getRequestBody()).path("text").asText());
            reply(exchange, 202, "{\"id\":\"" + task + "\",\"status\":\"QUEUED\"}");
        });
        server.createContext("/api/v1/tasks/" + task, exchange ->
            reply(exchange, 200, "{\"status\":\"SUCCEEDED\",\"answer\":\"Ответ получен\"}"));

        assertThat(chat("\nПривет, агент!\n//etc/example\n/status\n/exit\nлишнее\n")).isZero();
        assertThat(created).containsExactly("CLI");
        assertThat(texts).containsExactly("Привет, агент!", "/etc/example");
        assertThat(keys).hasSize(2).doesNotHaveDuplicates().allSatisfy(UUID::fromString);
        assertThat(stdout.toString()).contains("Ассистент > Ответ получен", "Чат закрыт")
            .doesNotContain("QUEUED", "SUCCEEDED", TOKEN);
        assertThat(stderr.toString()).isEmpty();
    }

    @Test
    void chatUsesStableMenuNumbersAndSurvivesInvalidCommandsAndApiErrors() {
        var dialog = 17;
        var task = UUID.randomUUID();
        var paths = new CopyOnWriteArrayList<String>();
        server.createContext("/api/v1/", exchange -> {
            String path = exchange.getRequestURI().getPath().substring("/api/v1/".length());
            paths.add(path);
            if (path.equals("conversations")) {
                reply(exchange, 200, "{\"items\":[{\"number\":17,\"title\":\"Тест Telegram\"}]}");
            } else if (path.equals("conversations/17")) {
                reply(exchange, 200, "{\"number\":17,\"title\":\"Тест Telegram\"}");
            } else if (path.equals("conversations/" + dialog + "/tasks")) {
                reply(exchange, 200, "{\"items\":[{\"id\":\"" + task + "\",\"source\":\"TELEGRAM\",\"status\":\"FAILED\"}]}");
            } else if (path.equals("tasks/" + task)) {
                reply(exchange, 200, "{\"status\":\"FAILED\",\"error\":{\"code\":\"INTERRUPTED\",\"message\":\"Сбой\"}}");
            } else if (path.equals("reminders")) {
                reply(exchange, 200, "{\"items\":[{\"status\":\"ACTIVE\",\"text\":\"Защита\"}]}");
            } else {
                reply(exchange, 404, "{\"error\":{\"code\":\"NOT_FOUND\",\"message\":\"Нет диалога\"}}");
            }
        });
        String input = "/start\n/typo\n/use 2\n/conversations\n/use 17\n/use " + UUID.randomUUID()
            + "\n/tasks\n/status 1\n/reminders\n";
        assertThat(chat(input, "chat")).isZero();
        assertThat(paths).hasSize(6);
        assertThat(stdout.toString()).contains("Неизвестная команда", "Тест Telegram",
            "Выбран диалог №17", "Укажите номер диалога", "Нет диалога", "TELEGRAM", "INTERRUPTED", "Защита", "Чат закрыт");
    }

    @Test
    void contextAcceptsOnlyDialogNumbersAndDoesNotChangeSelection() {
        var paths = new CopyOnWriteArrayList<String>();
        server.createContext("/api/v1/conversations/", exchange -> {
            var path = exchange.getRequestURI().getPath().substring("/api/v1/conversations/".length());
            paths.add(exchange.getRequestMethod() + " " + path);
            reply(exchange, 200, path.equals("2") ? "{\"number\":2,\"title\":\"Demo\"}"
                    : "{\"text\":\"Отчёт " + path.charAt(0) + "\"}");
        });
        assertThat(chat("/context\n/context 0\n/context 1 2\n/context " + UUID.randomUUID()
                + "\n/context 3\n/use 2\n/context 1\n/context\n/exit\n")).isZero();
        assertThat(stdout.toString()).contains("Выберите диалог", "Укажите номер", "/context 2", "Отчёт 3", "Отчёт 1", "Отчёт 2");
        assertThat(paths).containsExactly("GET 3/context", "GET 2", "GET 1/context", "GET 2/context");
    }

    @Test
    void keepsSingleCommandSubmitAndWaitForScripts() {
        var dialog = "42";
        var task = UUID.randomUUID();
        server.createContext("/api/v1/conversations/" + dialog + "/tasks", exchange ->
            reply(exchange, 202, "{\"id\":\"" + task + "\",\"status\":\"QUEUED\"}"));
        server.createContext("/api/v1/tasks/" + task, exchange ->
            reply(exchange, 200, "{\"status\":\"SUCCEEDED\",\"answer\":\"OK\"}"));
        assertThat(chat("", "submit", dialog.toString(), "hello", "--wait")).isZero();
        assertThat(stdout.toString()).contains("QUEUED", "OK").doesNotContain("Вы >");
        assertThat(stderr.toString()).contains("Idempotency-Key").doesNotContain(TOKEN);
    }

    private int chat(String input, String... args) {
        var cli = new AssistantCli(TOKEN, new StringReader(input)).commandLine()
            .setOut(new PrintWriter(stdout, true)).setErr(new PrintWriter(stderr, true));
        var options = new java.util.ArrayList<>(java.util.List.of("--url", "http://127.0.0.1:" + server.getAddress().getPort()));
        options.addAll(java.util.List.of(args));
        return cli.execute(options.toArray(String[]::new));
    }

    private void reply(HttpExchange exchange, int code, String json) throws IOException {
        try (exchange) {
            var bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(code, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    @Test
    void distinguishesRejectedApiRequestFromFailedTask() {
        var id = UUID.randomUUID().toString();
        var auth = new AtomicReference<String>();
        server.createContext("/api/v1/tasks/" + id, exchange -> {
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = """
                {"status":"FAILED","error":{"code":"INTERRUPTED","message":"Worker restarted"}}
                """.getBytes(StandardCharsets.UTF_8);
            try (exchange) {
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.createContext("/api/v1/reminders", exchange -> {
            byte[] body = """
                {"error":{"code":"UNAUTHENTICATED","message":"Valid bearer token required"}}
                """.getBytes(StandardCharsets.UTF_8);
            try (exchange) {
                exchange.sendResponseHeaders(401, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        var cli = new AssistantCli(TOKEN).commandLine()
            .setOut(new PrintWriter(stdout, true)).setErr(new PrintWriter(stderr, true));
        String base = "http://127.0.0.1:" + server.getAddress().getPort();

        assertThat(cli.execute("--url", base, "result", id)).isEqualTo(1);
        assertThat(auth.get()).isEqualTo("Bearer " + TOKEN);
        assertThat(cli.execute("--url", base, "reminders")).isEqualTo(1);
        assertThat(stdout.toString()).isEmpty();
        assertThat(stderr.toString()).contains("INTERRUPTED: Worker restarted",
            "UNAUTHENTICATED: Valid bearer token required").doesNotContain(TOKEN);
    }
}
