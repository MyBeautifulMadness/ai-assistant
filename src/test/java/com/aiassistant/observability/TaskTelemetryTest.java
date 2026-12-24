package com.aiassistant.observability;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.aiassistant.agent.DefaultToolExecutor;
import com.aiassistant.agent.DefaultToolRegistry;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.ChatRequest;
import com.aiassistant.contracts.llm.Message;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.contracts.llm.ToolCall;
import com.aiassistant.gateway.GatewayFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class TaskTelemetryTest {
    @Test
    void correlatesLogsAndOtlpSpansWithoutRecordingRequestContent() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var exported = new LinkedBlockingQueue<byte[]>();
        var propagated = new AtomicReference<String>();
        server.createContext("/v1/traces", exchange -> {
            try (exchange) {
                exported.add(exchange.getRequestBody().readAllBytes());
                exchange.getResponseHeaders().set("Content-Type", "application/x-protobuf");
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                propagated.set(exchange.getRequestHeaders().getFirst("traceparent"));
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("x-litellm-response-cost", "0.0000025");
                exchange.getResponseHeaders().set("x-litellm-call-id", "550e8400-e29b-41d4-a716-446655440000");
                byte[] response = """
                    {"model":"provider-model","choices":[{"finish_reason":"stop",
                    "message":{"role":"assistant","content":"private-answer"}}],
                    "usage":{"prompt_tokens":8,"completion_tokens":2}}
                    """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        var telemetry = new TaskTelemetry(baseUrl + "/v1/traces");
        var logger = (Logger) LoggerFactory.getLogger(TaskTelemetry.class);
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        var context = new ExecutionContext(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "abcdef0123456789".repeat(2), UUID.randomUUID(), ".", Instant.now().plusSeconds(20));
        try {
            try (var task = telemetry.start("task.execute", SpanKind.INTERNAL, context)) {
                var root = Span.current().getSpanContext();
                assertThat(root.getTraceId()).isEqualTo(context.getTraceId());
                var json = new ObjectMapper();
                var client = GatewayFixture.client(json, baseUrl, "private-key", 2, telemetry);
                client.chat(new ChatRequest("assistant-chat",
                        List.of(new Message(Role.USER, "private-prompt", List.of(), null)), List.of(), 16),
                        context);
                var tools = new DefaultToolExecutor(new DefaultToolRegistry(List.of()), json, telemetry);
                tools.execute(new ToolCall("private-call-id", "private-unknown-tool", "{\"arg\":\"private-argument\"}"),
                        context);
                assertThat(Span.current().getSpanContext()).isEqualTo(root);
                task.success();
            }
            assertThat(Span.current().getSpanContext().isValid()).isFalse();
        } finally {
            logger.detachAppender(logs);
            telemetry.shutdown();
            server.stop(0);
        }

        assertThat(propagated.get()).matches("00-" + context.getTraceId() + "-[0-9a-f]{16}-01");
        byte[] bytes = exported.poll(1, TimeUnit.SECONDS);
        assertThat(bytes).isNotNull();
        assertThat(HexFormat.of().formatHex(bytes)).contains(context.getTraceId(),
                propagated.get().substring(36, 52));
        assertThat(new String(bytes, StandardCharsets.ISO_8859_1))
                .contains("task.execute", "llm.chat", "tool.execute", "cost_usd", "input_tokens")
                .doesNotContain("private-");
        assertThat(logs.list).hasSize(3).allSatisfy(event ->
                assertThat(event.getKeyValuePairs().toString()).contains(context.getTraceId()).doesNotContain("private-"));
        assertThat(logs.list.getFirst().getKeyValuePairs().toString())
                .contains("cost_usd", "input_tokens", "output_tokens", "litellm_call_id");
        assertThat(logs.list.get(1).getKeyValuePairs().toString()).contains("UNKNOWN_TOOL");
    }
}
