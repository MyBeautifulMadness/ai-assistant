package com.aiassistant.cli;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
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
