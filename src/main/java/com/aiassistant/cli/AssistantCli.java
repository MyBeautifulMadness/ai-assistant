package com.aiassistant.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

@Command(name = "assistant", mixinStandardHelpOptions = true, description = "Submit and track tasks over the assistant API.")
public final class AssistantCli implements Runnable {
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String token;

    @Spec
    CommandSpec spec;
    @Option(names = "--url", defaultValue = "${env:ASSISTANT_URL:-http://127.0.0.1:8080}",
        description = "Backend base URL. Defaults to ASSISTANT_URL or the local server.")
    URI base;

    public AssistantCli() {
        this(System.getenv("CLI_TOKEN"));
    }

    AssistantCli(String token) {
        this.token = token;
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
    public void run() {
        spec.commandLine().usage(spec.commandLine().getOut());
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
    int submit(@Parameters(index = "0", paramLabel = "CONVERSATION") UUID conversation,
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
    int list(@Parameters(paramLabel = "CONVERSATION") UUID conversation,
            @Option(names = "--offset", defaultValue = "0") int offset,
            @Option(names = "--limit", defaultValue = "20") int limit) throws IOException, InterruptedException {
        return print(request(paged("conversations/" + conversation + "/tasks", offset, limit), null, null));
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
            throw new CliFailure(message);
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

    private static String paged(String path, int offset, int limit) {
        return path + "?offset=" + offset + "&limit=" + limit;
    }

    private static String formatError(JsonNode error, String fallback) {
        return error.isObject() ? error.path("code").asText("ERROR") + ": " + error.path("message").asText(fallback) : fallback;
    }

    private static final class CliFailure extends RuntimeException {
        CliFailure(String message) { super(message); }
    }
}
