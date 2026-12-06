package com.aiassistant.mcp;

import com.aiassistant.contracts.common.*;
import com.aiassistant.contracts.mcp.McpClient;
import com.aiassistant.contracts.mcp.McpToolDefinition;
import com.aiassistant.contracts.tool.ToolExecutionContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

class StdioMcpClientTest {
    private final ObjectMapper json = new ObjectMapper();

    private McpClient client(String mode) {
        String binary = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        return new StdioMcpClient(json, "local", List.of(Path.of(System.getProperty("java.home"), "bin", binary).toString(),
            "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
            DemoMcpServer.class.getName(), mode), Duration.ofSeconds(20));
    }

    private ToolExecutionContext context(Instant deadline) {
        return new ToolExecutionContext(new ExecutionContext(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            "1".repeat(32), UUID.randomUUID(), ".", deadline), "llm-id", UUID.randomUUID());
    }

    @Test
    void negotiatesDiscoversBothPagesAndInvokesEcho() {
        try (var client = client("ok")) {
            var info = client.initialize();
            assertThat(info.getServerId()).isEqualTo("local");
            assertThat(info.getProtocolVersion()).isEqualTo("2025-03-26");
            assertThat(client.initialize()).isSameAs(info);
            assertThat(client.listTools()).extracting(McpToolDefinition::getName).containsExactly("about", "echo");
            var args = json.createObjectNode().put("text", "hello\n\u043c\u0438\u0440");
            var ctx = context(Instant.now().plusSeconds(10));
            assertThat(client.callTool("echo", args, ctx).getContent().get(0).get("text")).isEqualTo(args.get("text"));
            assertThat(client.callTool("fail", args, ctx).isIsError()).isTrue();
            assertCode(() -> client.callTool("rejected", args, ctx), ErrorCode.MCP_PROTOCOL_ERROR);
            assertThat(client.callTool("echo", args, ctx).isIsError()).isFalse();
        }
    }

    @Test
    void rejectsIncompatibleServersAndPaginationLoop() {
        for (var mode : List.of("version", "capability")) {
            try (var client = client(mode)) { assertCode(client::initialize, ErrorCode.MCP_PROTOCOL_ERROR); }
        }
        try (var client = client("cycle")) {
            client.initialize();
            assertCode(client::listTools, ErrorCode.MCP_PROTOCOL_ERROR);
        }
    }

    @Test
    void separatesProtocolFailuresFromDisconnect() {
        for (var method : List.of("wrong-id", "malformed", "disconnect")) {
            try (var client = client("ok")) {
                client.initialize();
                assertCode(() -> client.callTool(method, json.createObjectNode(), context(Instant.now().plusSeconds(5))),
                    method.equals("disconnect") ? ErrorCode.MCP_UNAVAILABLE : ErrorCode.MCP_PROTOCOL_ERROR);
            }
        }
    }

    @Test
    void stopsHungCallAtTaskDeadline() {
        try (var client = client("ok")) {
            client.initialize();
            assertCode(() -> client.callTool("wait", json.createObjectNode(), context(Instant.now().plusMillis(250))),
                ErrorCode.DEADLINE_EXCEEDED);
            assertCode(client::listTools, ErrorCode.MCP_UNAVAILABLE);
        }
    }

    @Test
    void springConfigurationIsOptionalAndLaunchFailureIsControlled() {
        var runner = new org.springframework.boot.test.context.runner.ApplicationContextRunner()
            .withBean(ObjectMapper.class, () -> json).withUserConfiguration(McpConfiguration.class);
        runner.run(app -> assertThat(app).doesNotHaveBean(McpClient.class));
        runner.withPropertyValues("assistant.mcp.server-id=test", "assistant.mcp.command[0]=missing-mcp-" + UUID.randomUUID(),
            "assistant.mcp.timeout=2s").run(app -> {
                assertThat(app).hasSingleBean(McpClient.class);
                assertCode(app.getBean(McpClient.class)::initialize, ErrorCode.MCP_UNAVAILABLE);
            });
    }

    private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable action, ErrorCode code) {
        assertThatThrownBy(action).isInstanceOfSatisfying(ContractException.class,
            e -> assertThat(e.getError().getCode()).isEqualTo(code));
    }
}
