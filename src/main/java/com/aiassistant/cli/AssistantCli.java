package com.aiassistant.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Callable;

@Command(name = "assistant", mixinStandardHelpOptions = true, description = "Start a chat or run a single API command.")
public final class AssistantCli implements Callable<Integer> {
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String token;
    private final BufferedReader input;

    @Spec
    CommandSpec spec;
    @Option(names = "--url", defaultValue = "${env:ASSISTANT_URL:-http://127.0.0.1:8080}",
        description = "Backend base URL. Defaults to ASSISTANT_URL or the local server.")
    URI base;

    public AssistantCli() {
        this(System.getenv("CLI_TOKEN"));
    }

    AssistantCli(String token) {
        this(token, System.console() == null ? new InputStreamReader(System.in, StandardCharsets.UTF_8)
                : System.console().reader());
    }

    AssistantCli(String token, Reader input) {
        this.token = token;
        this.input = new BufferedReader(input);
    }

    public static void main(String[] args) {
        System.exit(new AssistantCli().commandLine().execute(args));
    }

    CommandLine commandLine() {
        return new CommandLine(this).setExecutionExceptionHandler((exception, command, parsed) -> {
            if (exception instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                return 130;
            }
            String message = switch (exception) {
                case CliFailure failure -> failure.getMessage();
                case IOException io -> "Unable to complete the request. Check the backend URL and connectivity.";
                default -> "CLI request failed.";
            };
            command.getErr().println(message);
            return 1;
        });
    }

    @Override
    public Integer call() throws IOException, InterruptedException {
        return chat();
    }

    @Command(name = "chat", description = "Interactive chat. Type /help for commands.")
    int chat() throws IOException, InterruptedException {
        var chatToken = chatToken();
        if (chatToken == null || chatToken.isBlank()) {
            throw new CliFailure("Задайте CLI_TOKEN в окружении или в .env для локального чата.");
        }
        new InteractiveChat((path, body, key) -> request(path, body, key, chatToken),
                input, spec.commandLine().getOut()).run();
        return 0;
    }

    private String chatToken() throws IOException {
        // A project token must never follow an arbitrary --url or ASSISTANT_URL.
        if ((token == null || token.isBlank()) && URI.create("http://127.0.0.1:8080").equals(base)) {
            var file = Path.of(".env");
            if (Files.isRegularFile(file)) {
                var settings = new Properties();
                try (var reader = Files.newBufferedReader(file)) {
                    settings.load(reader);
                }
                return settings.getProperty("CLI_TOKEN");
            }
        }
        return token;
    }

    private int projectCommand(String command, String... args) throws IOException, InterruptedException {
        String input = args == null || args.length == 0 ? command : command + " " + String.join(" ", args);
        JsonNode reply = request("project/command", json.createObjectNode().put("command", input), null, chatToken());
        spec.commandLine().getOut().println(reply.path("text").asText("Нет данных о проекте."));
        return 0;
    }

    @Command(name = "project", description = "Show project status.")
    int project() throws IOException, InterruptedException {
        return projectCommand("/project");
    }

    @Command(name = "ideas", description = "List private backlog proposals.")
    int ideas(@Parameters(arity = "0..1", paramLabel = "PAGE") String[] args) throws IOException, InterruptedException {
        return projectCommand("/ideas", args);
    }

    @Command(name = "idea", description = "Show a private proposal.")
    int idea(@Parameters(paramLabel = "NUMBER") int number) throws IOException, InterruptedException {
        return projectCommand("/idea", String.valueOf(number));
    }

    @Command(name = "accept", description = "Preview or confirm publishing and approving a proposal.")
    int accept(@Parameters(arity = "1..2", paramLabel = "IDEA [CODE]") String[] args) throws IOException, InterruptedException {
        return projectCommand("/accept", args);
    }

    @Command(name = "decline", description = "Preview or confirm declining a proposal.")
    int decline(@Parameters(arity = "1..2", paramLabel = "IDEA [CODE]") String[] args) throws IOException, InterruptedException {
        return projectCommand("/decline", args);
    }

    @Command(name = "backlog", description = "List project issues.")
    int backlog(@Parameters(arity = "0..1", paramLabel = "PAGE") String[] args) throws IOException, InterruptedException {
        return projectCommand("/backlog", args);
    }

    @Command(name = "devlog", description = "Show the daily project log and publication status.")
    int devlog(@Parameters(arity = "0..1", paramLabel = "YYYY-MM-DD") String[] args) throws IOException, InterruptedException {
        return projectCommand("/devlog", args);
    }

    @Command(name = "progress", description = "Show the scheduler or one issue's analysis.")
    int progress(@Parameters(arity = "0..1", paramLabel = "NUMBER") String[] args) throws IOException, InterruptedException {
        return projectCommand("/progress", args);
    }

    @Command(name = "issue", description = "Show an issue.")
    int issue(@Parameters(arity = "1", paramLabel = "NUMBER") String[] args) throws IOException, InterruptedException {
        return projectCommand("/issue", args);
    }

    @Command(name = "questions", description = "List open project questions.")
    int questions(@Parameters(arity = "0..1") String[] args) throws IOException, InterruptedException {
        return projectCommand("/questions", args);
    }

    @Command(name = "answer", description = "Answer a project question by its number.")
    int answer(@Parameters(arity = "2..*") String[] args) throws IOException, InterruptedException {
        return projectCommand("/answer", args);
    }

    @Command(name = "analysis", description = "Show the issue analysis.")
    int analysis(@Parameters(arity = "1..2") String[] args) throws IOException, InterruptedException {
        return projectCommand("/analysis", args);
    }

    @Command(name = "diagram", description = "Show the issue diagram.")
    int diagram(@Parameters(arity = "1..2") String[] args) throws IOException, InterruptedException {
        return projectCommand("/diagram", args);
    }

    @Command(name = "revise", description = "Enable legacy corrections or target one criterion with confirmation.")
    int revise(@Parameters(arity = "1..3", paramLabel = "ISSUE [CRITERION [CODE]]") String[] args) throws IOException, InterruptedException {
        return projectCommand("/revise", args);
    }

    @Command(name = "rereview", description = "Preview or confirm one independent review of the unchanged plan.")
    int rereview(@Parameters(arity = "1..2", paramLabel = "ISSUE [CODE]") String[] args) throws IOException, InterruptedException {
        return projectCommand("/rereview", args);
    }

    @Command(name = "pr", description = "Show the pull request and its quality gate.")
    int pr(@Parameters(arity = "1") String number) throws IOException, InterruptedException {
        return projectCommand("/pr", new String[]{number});
    }

    @Command(name = "codereview", description = "Read code review results and evidence for a game issue.")
    int codereview(@Parameters(arity = "1..2") String[] args) throws IOException, InterruptedException {
        return projectCommand("/codereview", args);
    }

    @Command(name = "changes", description = "Read local development commits and checks.")
    int changes(@Parameters(arity = "1") String number) throws IOException, InterruptedException {
        return projectCommand("/changes", new String[]{number});
    }

    @Command(name = "refocus", description = "Preview or confirm a complete file for a stopped edit.")
    int refocus(@Parameters(arity = "2..3", paramLabel = "ISSUE PATH [CODE]") String[] args) throws IOException, InterruptedException {
        return projectCommand("/refocus", args);
    }

    @Command(name = "review", description = "Read the independent plan review.")
    int review(@Parameters(arity = "1..2") String[] args) throws IOException, InterruptedException {
        return projectCommand("/review", args);
    }

    @Command(name = "estimate", description = "Estimate development effort.")
    int estimate(@Parameters(arity = "1") String[] args) throws IOException, InterruptedException {
        return projectCommand("/estimate", args);
    }

    @Command(name = "export", description = "Save a project's analysis and diagram locally.")
    int exportIssue(@Parameters(arity = "1") String number) throws IOException, InterruptedException {
        String auth = chatToken();
        spec.commandLine().getOut().println(export((path, body, key) -> request(path, body, key, auth), number,
                Path.of("project-exports")));
        return 0;
    }

    static String export(InteractiveChat.Api api, String number, Path root) throws IOException, InterruptedException {
        if (!number.matches("[1-9][0-9]{0,8}")) return "Укажите номер задачи, например /export 1.";
        JsonNode files;
        try {
            files = api.request("project/issues/" + number + "/artifacts", null, null);
        } catch (CliFailure failure) {
            if (failure.status == 404) return "Документ ещё не готов. Проверьте /progress " + number + ".";
            throw failure;
        }
        String markdown = files.path("markdown").asText("");
        String diagram = files.path("diagram").asText("");
        if (markdown.isBlank() || diagram.isBlank()) return "Документ неполный. Проверьте /progress " + number + ".";
        try {
            Files.createDirectories(root);
            var folder = Files.createTempDirectory(root, "issue-" + number + "-");
            Files.writeString(folder.resolve("analysis.md"), markdown, java.nio.file.StandardOpenOption.CREATE_NEW);
            Files.writeString(folder.resolve("diagram.mmd"), diagram, java.nio.file.StandardOpenOption.CREATE_NEW);
            if (files.path("graph").path("steps").isArray()) {
                Files.writeString(folder.resolve("diagram.html"), PlanDiagram.render(files),
                        java.nio.file.StandardOpenOption.CREATE_NEW);
                return "Файлы analysis.md, diagram.mmd и diagram.html сохранены в " + folder.toAbsolutePath().normalize();
            }
            return "Документ analysis.md и схема diagram.mmd сохранены в " + folder.toAbsolutePath().normalize();
        } catch (IOException e) {
            return "Не удалось записать файлы. Проверьте права на папку project-exports и свободное место.";
        }
    }

    @Command(name = "approve", description = "Review or confirm approval.")
    int approve(@Parameters(arity = "1..2", paramLabel = "NUMBER[-END] [CODE]") String[] args) throws IOException, InterruptedException {
        return projectCommand("/approve", args);
    }

    @Command(name = "reject", description = "Review or confirm rejection.")
    int reject(@Parameters(arity = "1..2", paramLabel = "NUMBER[-END] [CODE]") String[] args) throws IOException, InterruptedException {
        return projectCommand("/reject", args);
    }

    @Command(name = "pause", description = "Pause new project steps.")
    int pause() throws IOException, InterruptedException {
        return projectCommand("/pause");
    }

    @Command(name = "resume", description = "Resume project steps.")
    int resume() throws IOException, InterruptedException {
        return projectCommand("/resume");
    }

    @Command(name = "sync", description = "Request GitHub synchronization.")
    int sync() throws IOException, InterruptedException {
        return projectCommand("/sync");
    }

    @Command(name = "model", description = "Show the configured chat and embedding models.")
    int model() throws IOException, InterruptedException {
        return print(request("model", null, null));
    }

    @Command(name = "context", description = "Show the last input breakdown and token usage for a conversation.")
    int context(@Parameters(paramLabel = "NUMBER") long number) throws IOException, InterruptedException {
        return print(request("conversations/" + number + "/context", null, null));
    }

    @Command(name = "cost", description = "Show daily token usage, costs and cache rates by model and task type.")
    int cost(@Parameters(arity = "0..1", paramLabel = "YYYY-MM-DD") String date) throws IOException, InterruptedException {
        return print(request(costPath(date), null, null));
    }

    static String costPath(String date) {
        return date == null || date.isBlank() ? "cost" : "cost?date=" + URLEncoder.encode(date, StandardCharsets.UTF_8);
    }

    @Command(name = "budget", description = "Show today's budget and reservations in API-equivalent USD.")
    int budget() throws IOException, InterruptedException {
        return print(request("budget", null, null));
    }

    @Command(name = "limits", description = "Show remaining Codex usage and reset times.")
    int limits() throws IOException, InterruptedException {
        return print(request("limits", null, null));
    }

    @Command(name = "host", description = "Show service checks after sleep.")
    int host() throws IOException, InterruptedException {
        return print(request("host", null, null));
    }

    @Command(name = "create", description = "Create a conversation.")
    int create(@Parameters(paramLabel = "TITLE") String title) throws IOException, InterruptedException {
        return print(request("conversations", json.createObjectNode().put("title", title), null));
    }

    @Command(name = "conversations", description = "List conversations.")
    int conversations(@Option(names = "--offset", defaultValue = "0") int offset,
            @Option(names = "--limit", defaultValue = "20") int limit) throws IOException, InterruptedException {
        return print(request(paged("conversations", offset, limit), null, null));
    }

    @Command(name = "submit", description = "Queue a task in a conversation.")
    int submit(@Parameters(index = "0", paramLabel = "NUMBER") long conversation,
            @Parameters(index = "1", paramLabel = "TEXT") String text,
            @Option(names = "--key", description = "Reuse the request UUID when retrying a submission.") UUID key,
            @Option(names = "--wait", description = "Wait for the result.") boolean wait)
            throws IOException, InterruptedException {
        UUID requestKey = key == null ? UUID.randomUUID() : key;
        spec.commandLine().getErr().println("Idempotency-Key: " + requestKey);
        var task = request("conversations/" + conversation + "/tasks", json.createObjectNode().put("text", text), requestKey);
        print(task);
        return wait ? result(UUID.fromString(task.path("id").asText()), true) : 0;
    }

    @Command(name = "list", description = "List tasks in a conversation.")
    int list(@Parameters(paramLabel = "NUMBER") long conversation,
            @Option(names = "--offset", defaultValue = "0") int offset,
            @Option(names = "--limit", defaultValue = "20") int limit) throws IOException, InterruptedException {
        return print(request(paged("conversations/" + conversation + "/tasks", offset, limit), null, null));
    }

    @Command(name = "rename", description = "Rename a conversation by number.")
    int rename(@Parameters(index = "0", paramLabel = "NUMBER") long number,
            @Parameters(index = "1", paramLabel = "TITLE") String title) throws IOException, InterruptedException {
        return print(request("conversations/" + number + "/rename", json.createObjectNode().put("title", title), null));
    }

    @Command(name = "delete", description = "Delete a conversation and its history, keeping shared memory.")
    int delete(@Parameters(paramLabel = "NUMBER") long number,
            @Option(names = "--confirm", required = true) boolean confirm) throws IOException, InterruptedException {
        if (!confirm) throw new CliFailure("Подтвердите удаление через --confirm.");
        return print(request("conversations/" + number + "/delete?confirm=true", json.createObjectNode(), null));
    }

    @Command(name = "memory", description = "List shared facts.")
    int memory(@Option(names = "--offset", defaultValue = "0") int offset,
            @Option(names = "--limit", defaultValue = "10") int limit) throws IOException, InterruptedException {
        return print(request(paged("memory", offset, limit), null, null));
    }

    @Command(name = "forget", description = "Forget one shared fact, keeping conversation history.")
    int forget(@Parameters(paramLabel = "NUMBER") long number,
            @Option(names = "--confirm", required = true) boolean confirm) throws IOException, InterruptedException {
        if (!confirm || number < 1) throw new CliFailure("Укажите номер факта и --confirm.");
        return print(request("memory/" + number + "/forget?confirm=true", json.createObjectNode(), null));
    }

    @Command(name = "reminders", description = "List your reminders.")
    int reminders(@Option(names = "--offset", defaultValue = "0") int offset,
            @Option(names = "--limit", defaultValue = "20") int limit) throws IOException, InterruptedException {
        return print(request(paged("reminders", offset, limit), null, null));
    }

    @Command(name = "status", description = "Get a task's current status.")
    int status(@Parameters(paramLabel = "TASK") UUID id) throws IOException, InterruptedException {
        return print(request("tasks/" + id, null, null));
    }

    @Command(name = "result", description = "Print the stored answer or error for a task.")
    int result(@Parameters(paramLabel = "TASK") UUID id,
            @Option(names = "--wait", description = "Wait for a terminal state.") boolean wait)
            throws IOException, InterruptedException {
        while (true) {
            var task = request("tasks/" + id, null, null);
            switch (task.path("status").asText()) {
                case "SUCCEEDED" -> {
                    spec.commandLine().getOut().println(task.path("answer").asText());
                    return 0;
                }
                case "FAILED" -> throw new CliFailure(formatError(task.path("error"), "Task failed."));
                case "QUEUED", "RUNNING" -> {
                    if (!wait) {
                        spec.commandLine().getErr().println("Task " + id + " is " + task.path("status").asText());
                        return 2;
                    }
                    Thread.sleep(2000);
                }
                default -> throw new CliFailure("Backend sent an invalid task status.");
            }
        }
    }

    private JsonNode request(String path, JsonNode body, UUID key) throws IOException, InterruptedException {
        return request(path, body, key, token);
    }

    private JsonNode request(String path, JsonNode body, UUID key, String token) throws IOException, InterruptedException {
        if (token == null || token.isBlank()) {
            throw new CliFailure("Set CLI_TOKEN in the environment.");
        }
        var request = HttpRequest.newBuilder(apiUrl(path)).timeout(Duration.ofSeconds(15))
            .header("Accept", "application/json").header("Authorization", "Bearer " + token);
        if (key != null) {
            request.header("Idempotency-Key", key.toString());
        }
        if (body != null) {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        }
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            String message = "Backend returned HTTP " + response.statusCode() + ".";
            try {
                var error = json.readTree(response.body());
                if (error != null) {
                    message = formatError(error.path("error"), message);
                }
            } catch (IOException ignored) {
                // A reverse proxy may return an HTML error body.
            }
            throw new CliFailure(message, response.statusCode());
        }
        return json.readTree(response.body());
    }

    private URI apiUrl(String path) {
        String scheme = base.getScheme();
        String host = base.getHost();
        boolean localHttp = "http".equalsIgnoreCase(scheme)
            && ("localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host));
        if (host == null || base.getUserInfo() != null || base.getQuery() != null || base.getFragment() != null
                || !localHttp && !"https".equalsIgnoreCase(scheme)) {
            throw new CliFailure("Use HTTPS or a loopback HTTP backend URL.");
        }
        return URI.create(base.toString().replaceAll("/+$", "") + "/api/v1/" + path);
    }

    private int print(JsonNode value) {
        spec.commandLine().getOut().println(value.toPrettyString());
        return 0;
    }

    static String paged(String path, int offset, int limit) {
        return path + "?offset=" + offset + "&limit=" + limit;
    }

    static String formatError(JsonNode error, String fallback) {
        return error.isObject() ? error.path("code").asText("ERROR") + ": " + error.path("message").asText(fallback) : fallback;
    }

    static final class CliFailure extends RuntimeException {
        final int status;
        CliFailure(String message) { this(message, 0); }
        CliFailure(String message, int status) {
            super(message);
            this.status = status;
        }
    }
}
