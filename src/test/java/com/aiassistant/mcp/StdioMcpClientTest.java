package com.aiassistant.mcp;

import com.aiassistant.contracts.common.*;
import com.aiassistant.agent.DefaultAgent;
import com.aiassistant.agent.DefaultToolExecutor;
import com.aiassistant.agent.DefaultToolRegistry;
import com.aiassistant.contracts.agent.AgentRequest;
import com.aiassistant.contracts.llm.*;
import com.aiassistant.contracts.memory.ContextManager;
import com.aiassistant.contracts.memory.PreparedContext;
import com.aiassistant.contracts.mcp.McpServerInfo;
import com.aiassistant.contracts.mcp.McpCallResult;
import com.aiassistant.contracts.tool.ToolDefinition;
import static org.mockito.Mockito.*;
import com.aiassistant.contracts.mcp.McpClient;
import com.aiassistant.contracts.mcp.McpToolDefinition;
import com.aiassistant.contracts.tool.ToolExecutionContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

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
            .withBean(com.aiassistant.contracts.tool.ToolRegistry.class, () -> new com.aiassistant.agent.DefaultToolRegistry(List.of()))
            .withBean(ObjectMapper.class, () -> json).withUserConfiguration(McpConfiguration.class);
        runner.run(app -> assertThat(app).doesNotHaveBean(McpClient.class));
        runner.withPropertyValues("GITHUB_MCP_TOKEN=").run(app -> assertThat(app).doesNotHaveBean(McpClient.class));
        runner.withPropertyValues("assistant.mcp.server-id=test", "assistant.mcp.command[0]=missing-mcp-" + UUID.randomUUID(),
            "assistant.mcp.timeout=2s").run(app -> {
                assertThat(app).hasSingleBean(McpClient.class);
                assertCode(app.getBean(McpClient.class)::initialize, ErrorCode.MCP_UNAVAILABLE);
            });
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GITHUB_MCP_TEST", matches = "true")
    void discoversOnlySelectedReadOnlyToolsFromOfficialDockerImage() {
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
            .withBean(com.aiassistant.contracts.tool.ToolRegistry.class, () -> new DefaultToolRegistry(List.of()))
            .withBean(ObjectMapper.class, () -> json).withUserConfiguration(McpConfiguration.class)
            .withPropertyValues("GITHUB_MCP_TOKEN=offline-discovery-only")
            .run(app -> {
                var registry = app.getBean(com.aiassistant.contracts.tool.ToolRegistry.class);
                var execution = context(Instant.now().plusSeconds(10)).getExecution();
                var definitions = registry.definitions(execution);
                assertThat(definitions).extracting(ToolDefinition::getName).containsExactlyInAnyOrder(
                    "mcp_github_list_branches", "mcp_github_list_commits", "mcp_github_get_latest_release");
                for (var definition : definitions) {
                    assertThat(definition.getParameters().toString()).doesNotContain("x-mcp-header", "offline-discovery-only");
                }
            });
    }

    @Test
    void validatesGitHubFieldsAndRemovesOnlyTransportAnnotations() throws Exception {
        var client = mock(McpClient.class);
        var schema = json.readTree("""
            {"type":"object","properties":{
                "owner":{"type":"string","x-mcp-header":"owner"},
                "fields":{"type":"array","items":{"type":"string","enum":["sha","html_url"]}}
            },"required":["owner"]}
            """);
        var registry = new DefaultToolRegistry(List.of());
        var remote = new McpToolDefinition("list_commits", "Commits", schema);
        registry.register(new McpToolAdapter(client, "mcp_github_list_commits", remote));
        var ctx = context(Instant.now().plusSeconds(10)).getExecution();
        assertThat(registry.definitions(ctx).getFirst().getParameters().toString()).doesNotContain("x-mcp-header");
        assertThat(remote.getInputSchema().at("/properties/owner/x-mcp-header").asText()).isEqualTo("owner");
        var executor = new DefaultToolExecutor(registry, json);
        var invalid = new ToolCall("bad", "mcp_github_list_commits", """
            {"owner":"example","fields":["invalid"]}
            """);
        assertThat(executor.execute(invalid, ctx).getError().getCode()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
        verifyNoInteractions(client);
        var valid = new ToolCall("ok", "mcp_github_list_commits", """
            {"owner":"example","fields":["sha"]}
            """);
        when(client.callTool(eq("list_commits"), any(), any())).thenReturn(new McpCallResult(json.createArrayNode(), null, false));
        assertThat(executor.execute(valid, ctx).getError()).isNull();
        verify(client).callTool(eq("list_commits"), eq(json.readTree(valid.getArguments())), any());
    }

    @Test
    void largeGitHubResponsesKeepReleaseAndCommitIdentifiersWithinTheLimit() throws Exception {
        var client = mock(McpClient.class);
        var ctx = context(Instant.now().plusSeconds(10));
        var schema = json.createObjectNode().put("type", "object");
        var release = json.createObjectNode().put("tag_name", "v2.4.1").put("html_url", "https://example.org/release");
        release.putArray("assets").add("large".repeat(5000));
        var commits = json.createArrayNode();
        for (int i = 0; i < 50; i++) commits.addObject().put("sha", "commit-" + i).put("body", "x".repeat(500));
        var branches = json.createArrayNode();
        branches.addObject().put("name", "main").put("details", "large".repeat(5000));
        for (var name : List.of("get_latest_release", "list_commits", "list_branches")) {
            var source = switch (name) {
                case "get_latest_release" -> release;
                case "list_commits" -> commits;
                default -> branches;
            };
            var blocks = json.createArrayNode();
            blocks.addObject().put("type", "text").put("text", source.toString());
            when(client.callTool(eq(name), any(), any())).thenReturn(new McpCallResult(blocks, null, false));
            var tool = new McpToolAdapter(client, "mcp_github_" + name, new McpToolDefinition(name, name, schema));
            var result = tool.execute(json.createObjectNode(), ctx);
            assertThat(result.isTruncated()).isTrue();
            assertThat(json.writeValueAsBytes(result.getData()).length).isLessThanOrEqualTo(16 * 1024);
            var compact = json.readTree(result.getData().at("/content/0/text").asText());
            switch (name) {
                case "get_latest_release" -> {
                    assertThat(compact.path("tag_name").asText()).isEqualTo("v2.4.1");
                    assertThat(compact.path("html_url").asText()).isEqualTo("https://example.org/release");
                    assertThat(compact.has("assets")).isFalse();
                }
                case "list_commits" -> {
                    assertThat(compact).hasSize(20);
                    assertThat(compact.at("/0/sha").asText()).isEqualTo("commit-0");
                }
                default -> assertThat(compact.at("/0/name").asText()).isEqualTo("main");
            }
        }
    }

    @Test
    void agentReceivesMcpFailureAndEchoInCallOrder() {
        try (var client = client("agent-errors")) {
            var registry = new DefaultToolRegistry(List.of());
            new McpToolDiscovery(client, registry).afterSingletonsInstantiated();
            var execution = context(Instant.now().plusSeconds(30)).getExecution();
            var memory = mock(ContextManager.class);
            var messages = new java.util.ArrayList<Message>();
            messages.add(new Message(Role.USER, "echo hello", List.of(), null));
            when(memory.prepare(any(), eq(execution))).thenAnswer(c -> new PreparedContext(messages, 100, false));
            doAnswer(c -> { messages.add(c.getArgument(0)); return null; }).when(memory).append(any(), anyInt(), eq(execution));
            var llm = mock(LlmClient.class);
            when(llm.chat(any(), eq(execution))).thenAnswer(c -> {
                ChatRequest chat = c.getArgument(0);
                if (chat.getMessages().getLast().getRole() == Role.USER) {
                    var echo = chat.getTools().stream().filter(t -> t.getName().equals("mcp_local_echo")).findFirst().orElseThrow();
                    assertThat(echo.getParameters().path("type").asText()).isEqualTo("object");
                    assertThat(chat.getTools()).extracting(ToolDefinition::getName).contains("mcp_local_fail");
                    var failed = new ToolCall("model-fail", "mcp_local_fail", "{}");
                    var call = new ToolCall("model-echo", echo.getName(), "{\"text\":\"hello\"}");
                    return new ChatResponse(new Message(Role.ASSISTANT, null, List.of(failed, call), null),
                        FinishReason.TOOL_CALLS, null, "demo");
                }
                var results = chat.getMessages().stream().filter(message -> message.getRole() == Role.TOOL).toList();
                assertThat(results).extracting(Message::getToolCallId).containsExactly("model-fail", "model-echo");
                assertThat(json.readTree(results.getFirst().getContent()).at("/error/code").asText())
                    .isEqualTo(ErrorCode.TOOL_FAILED.name());
                assertThat(json.readTree(results.getLast().getContent()).at("/data/content/0/text").asText())
                    .isEqualTo("hello");
                return new ChatResponse(new Message(Role.ASSISTANT, "done", List.of(), null), FinishReason.STOP, null, "demo");
            });
            var agent = new DefaultAgent(llm, memory, registry, new DefaultToolExecutor(registry, json), json, "demo", 8192, 1024, 2);
            assertThat(agent.run(new AgentRequest(execution, "echo hello")).getAnswer()).isEqualTo("done");
        }
    }

    @Test
    void normalizesCollisionsAndBoundsUntrustedContent() {
        var client = mock(McpClient.class);
        when(client.initialize()).thenReturn(new McpServerInfo("local", "2025-03-26", "demo", "1"));
        var schema = json.createObjectNode().put("type", "object");
        String longName = "long".repeat(25);
        when(client.listTools()).thenReturn(List.of(new McpToolDefinition("a.b", null, schema),
            new McpToolDefinition("a_b", null, schema), new McpToolDefinition(longName, null, schema),
            new McpToolDefinition("invalid", null, schema.deepCopy().put("unexpected", true))));
        var registry = new DefaultToolRegistry(List.of());
        new McpToolDiscovery(client, registry).afterSingletonsInstantiated();
        var ctx = context(Instant.now().plusSeconds(5)).getExecution();
        var defs = registry.definitions(ctx);
        assertThat(defs).hasSize(3);
        assertThat(defs).extracting(ToolDefinition::getName).doesNotHaveDuplicates().allMatch(n -> n.matches("[A-Za-z0-9_-]{1,64}"));
        String alias = defs.stream().filter(d -> d.getDescription().equals("a.b")).findFirst().orElseThrow().getName();
        var content = json.createArrayNode();
        content.addObject().put("type", "image").put("data", "secret");
        content.addObject().put("type", "text").put("text", "x".repeat(20000));
        when(client.callTool(eq("a.b"), any(), any())).thenReturn(new McpCallResult(content, null, true));
        var executor = new DefaultToolExecutor(registry, json);
        var call = new ToolCall("id", alias, "{}");
        var result = executor.execute(call, ctx);
        assertThat(result.getError().getCode()).isEqualTo(ErrorCode.TOOL_FAILED);
        assertThat(result.isTruncated()).isTrue();
        assertThat(result.getData().toString()).contains("omitted").doesNotContain("secret", "xxxx");
        when(client.callTool(eq("a.b"), any(), any())).thenThrow(new ContractException(new ErrorInfo(ErrorCode.MCP_UNAVAILABLE, "offline", false)));
        assertThat(executor.execute(call, ctx).getError().getCode()).isEqualTo(ErrorCode.MCP_UNAVAILABLE);
    }

    private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable action, ErrorCode code) {
        assertThatThrownBy(action).isInstanceOfSatisfying(ContractException.class,
            e -> assertThat(e.getError().getCode()).isEqualTo(code));
    }
}
