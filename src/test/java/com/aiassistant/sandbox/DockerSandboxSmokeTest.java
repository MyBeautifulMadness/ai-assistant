package com.aiassistant.sandbox;

import com.aiassistant.agent.DefaultAgent;
import com.aiassistant.agent.DefaultToolExecutor;
import com.aiassistant.agent.DefaultToolRegistry;
import com.aiassistant.contracts.agent.AgentRequest;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.ChatResponse;
import com.aiassistant.contracts.llm.FinishReason;
import com.aiassistant.contracts.llm.Message;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.contracts.llm.ToolCall;
import com.aiassistant.contracts.system.ExecutionRequest;
import com.aiassistant.contracts.system.Platform;
import com.aiassistant.contracts.system.ShellType;
import com.aiassistant.contracts.tool.ToolDefinition;
import com.aiassistant.contracts.tool.ToolStatus;
import com.aiassistant.gateway.GatewayFixture;
import com.aiassistant.support.ContractFakes;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class DockerSandboxSmokeTest {
    private static final String ENABLE_DOCKER_TESTS = "RUN_DOCKER_SANDBOX_TESTS";

    @TempDir
    Path root;

    @Test
    @EnabledIfEnvironmentVariable(named = ENABLE_DOCKER_TESTS, matches = "true")
    void enforcesIsolationResourceLimitsAndOutputCap() throws Exception {
        var context = newExecution(".");
        Path workspace = createWorkingDirectory(context);
        Files.writeString(root.resolve(".env"), "SANDBOX_TEST_SECRET=outside-workspace");
        var sandbox = new DockerSandboxExecutor(new WorkspacePaths(root), new DockerCli(), true, 1000, 1000);
        var request = new ExecutionRequest(Platform.LINUX, ShellType.BASH, """
            set -e
            test "$PWD" = /workspace
            test "$(id -u)" -ne 0
            grep -Eq '^CapEff:[[:space:]]+0+$' /proc/self/status
            grep -Eq '^NoNewPrivs:[[:space:]]+1$' /proc/self/status
            test ! -S /var/run/docker.sock
            test ! -e /dev/shm
            test ! -r ../.env
            test ! -r .env
            test -z "${RUN_DOCKER_SANDBOX_TESTS+x}"
            if touch /outside-workspace 2>/dev/null; then exit 1; fi
            set -- /sys/class/net/*
            test "$#" -eq 1
            test "$1" = /sys/class/net/lo
            if test -f /sys/fs/cgroup/cpu.max; then
                read -r quota period </sys/fs/cgroup/cpu.max
                test "$quota" -eq "$period"
                test "$(cat /sys/fs/cgroup/memory.max)" -eq 134217728
                test "$(cat /sys/fs/cgroup/pids.max)" -eq 64
            else
                cpu_quota=$(find /sys/fs/cgroup -name cpu.cfs_quota_us | head -n 1)
                test "$(cat "$cpu_quota")" -eq "$(cat "${cpu_quota%/*}/cpu.cfs_period_us")"
                test "$(cat /sys/fs/cgroup/memory/memory.limit_in_bytes)" -eq 134217728
                test "$(cat /sys/fs/cgroup/pids/pids.max)" -eq 64
            fi
            printf 'sandbox-ok' > result.txt
            yes x | head -c 40000
            yes y | head -c 40000 >&2
            """, ".", Duration.ofSeconds(30));

        var result = sandbox.execute(request, context);

        assertThat(result.isTimedOut()).isFalse();
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
        assertThat(result.isOutputTruncated()).isTrue();
        assertThat(result.getStdout()).isEqualTo("x\n".repeat(16384));
        assertThat(result.getStderr()).isEqualTo("y\n".repeat(16384));
        assertThat(Files.readString(workspace.resolve("result.txt"))).isEqualTo("sandbox-ok");
        assertThat(Files.readString(root.resolve(".env"))).isEqualTo("SANDBOX_TEST_SECRET=outside-workspace");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = ENABLE_DOCKER_TESTS, matches = "true")
    void timesOutAndRemovesTheRunningContainer() throws Exception {
        var context = newExecution(".");
        Path workspace = createWorkingDirectory(context);
        try (var app = workspaceTools(true)) {
            var executor = app.getBean(DefaultToolExecutor.class);
            var result = executor.execute(new ToolCall("timeout", "execute_shell", """
                {"command":"printf ready > started.txt; sleep 20; printf late > late.txt","timeoutSeconds":5}
                """), context);

            assertThat(result.getError().getCode()).isEqualTo(ErrorCode.TIMEOUT);
            assertThat(result.getData().path("timedOut").asBoolean()).isTrue();
            assertThat(result.getData().path("exitCode").isNull()).isTrue();
            assertThat(Files.readString(workspace.resolve("started.txt"))).isEqualTo("ready");
            assertThat(workspace.resolve("late.txt")).doesNotExist();
            var containers = new DockerCli().run(root.resolve("cli"), List.of("container", "ls", "--all", "--quiet",
                "--filter", "label=" + DockerSandboxExecutor.TASK_LABEL + "=" + context.getTaskId()), null,
                Duration.ofSeconds(5));
            assertThat(containers.succeeded()).isTrue();
            assertThat(containers.stdout()).isBlank();
        }
    }

    @Test
    void registersWorkspaceToolsAndValidatesTheirSchemas() {
        try (var app = workspaceTools(false)) {
            var execution = newExecution(".");
            var registry = app.getBean(DefaultToolRegistry.class);
            assertThat(registry.definitions(execution)).extracting(ToolDefinition::getName)
                .containsExactlyInAnyOrder("read_file", "write_file", "edit_file", "list_directory",
                    "directory_tree", "search_files", "load_instructions", "load_skill", "execute_shell");
            var executor = app.getBean(DefaultToolExecutor.class);
            var invalid = executor.execute(new ToolCall("bad-depth", "directory_tree",
                """
                {"path":".","maxDepth":0}
                """), execution);
            assertThat(invalid.getError().getCode()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
            var disabled = executor.execute(new ToolCall("disabled", "execute_shell",
                """
                {"command":"printf hello"}
                """), execution);
            assertThat(disabled.getError().getCode()).isEqualTo(ErrorCode.SANDBOX_UNAVAILABLE);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = ENABLE_DOCKER_TESTS, matches = "true")
    void agentLoadsInstructionsEditsFilesAndRunsPowerShell() throws Exception {
        var execution = newExecution("project files");
        Path workDir = createWorkingDirectory(execution);
        Files.writeString(workDir.resolve("AGENTS.md"), "Use UTF-8 for fixtures.");
        Path skill = Files.createDirectories(workDir.getParent().resolve(".agents/skills/fixture"));
        Files.writeString(skill.resolve("SKILL.md"), """
            ---
            name: fixture
            description: Check a workspace fixture
            ---
            Verify the fixture through the shell.
            """);
        try (var app = workspaceTools(true)) {
            var json = app.getBean(ObjectMapper.class);
            var args = json.createObjectNode().put("shell", "powershell").put("command", """
                if (-not $IsLinux -or $PSVersionTable.PSVersion.Major -lt 7) { exit 1 }
                $content = Get-Content -LiteralPath 'result.txt' -Raw
                if ($content -ne 'тест') { exit 2 }
                [Console]::Write((Get-Location).Path)
                """);
            var calls = List.of(
                new ToolCall("instructions", "load_instructions", """
                    {"path":"project files"}
                    """),
                new ToolCall("skill", "load_skill", """
                    {"name":"fixture"}
                    """),
                new ToolCall("write", "write_file", """
                    {"path":"project files/result.txt","content":"before"}
                    """),
                new ToolCall("edit", "edit_file", """
                    {"path":"project files/result.txt","oldText":"before","newText":"тест"}
                    """),
                new ToolCall("read", "read_file", """
                    {"path":"project files/result.txt"}
                    """),
                new ToolCall("tree", "directory_tree", """
                    {"path":"project files","maxDepth":1}
                    """),
                new ToolCall("outside", "read_file", """
                    {"path":"../.env"}
                    """),
                new ToolCall("shell", "execute_shell", args.toString()));
            var llm = ContractFakes.llm(
                new ChatResponse(new Message(Role.ASSISTANT, null, calls, null),
                    FinishReason.TOOL_CALLS, null, "assistant-chat"),
                new ChatResponse(new Message(Role.ASSISTANT, "Done", List.of(), null),
                    FinishReason.STOP, null, "assistant-chat"));
            var history = new ArrayList<>(List.of(new Message(Role.USER, "Run PowerShell", List.of(), null)));
            var context = ContractFakes.context(history);
            doAnswer(invocation -> {
                history.add(invocation.getArgument(0));
                return null;
            }).when(context).append(any(), anyInt(), same(execution));
            var agent = new DefaultAgent(llm, context, app.getBean(DefaultToolRegistry.class),
                app.getBean(DefaultToolExecutor.class), json, "assistant-chat", 8192, 1024, 3);

            var answer = agent.run(new AgentRequest(execution, "Run PowerShell"));

            assertThat(answer.getAnswer()).isEqualTo("Done");
            for (var message : history.subList(2, 2 + calls.size())) {
                var result = json.readTree(message.getContent());
                if ("outside".equals(message.getToolCallId())) {
                    assertThat(result.at("/error/code").asText()).isEqualTo(ErrorCode.ACCESS_DENIED.name());
                } else {
                    assertThat(result.path("status").asText()).as(result.toString()).isEqualTo(ToolStatus.SUCCESS.name());
                }
            }
            assertThat(json.readTree(history.get(6).getContent()).at("/data/content").asText()).isEqualTo("тест");
            assertThat(json.readTree(history.get(9).getContent()).at("/data/stdout").asText())
                .isEqualTo("/workspace/project files");
            assertThat(Files.readString(workDir.resolve("result.txt"))).isEqualTo("тест");
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_CHAT_GATEWAY_SMOKE", matches = "true")
    void liveAgentReadsRandomValueFromIsolatedWorkspace() throws Exception {
        var execution = newExecution(".");
        String value = UUID.randomUUID().toString();
        Files.writeString(createWorkingDirectory(execution).resolve("demo.txt"), value);
        String prompt = "Вызови read_file для demo.txt. Верни только содержимое файла.";
        try (var app = workspaceTools(false)) {
            var json = app.getBean(ObjectMapper.class);
            var llm = GatewayFixture.client(json, "http://127.0.0.1:4000", System.getenv("LITELLM_API_KEY"), 1536);
            var history = new ArrayList<>(List.of(new Message(Role.USER, prompt, List.of(), null)));
            var context = ContractFakes.context(history);
            doAnswer(invocation -> {
                history.add(invocation.getArgument(0));
                return null;
            }).when(context).append(any(), anyInt(), same(execution));
            var agent = new DefaultAgent(llm, context, app.getBean(DefaultToolRegistry.class),
                app.getBean(DefaultToolExecutor.class), json, "assistant-chat", 16384, 1024, 3);

            var result = agent.run(new AgentRequest(execution, prompt));

            assertThat(history.get(1).getToolCalls()).extracting(ToolCall::getName).contains("read_file");
            assertThat(result.getAnswer().strip()).isEqualTo(value);
        }
    }

    private AnnotationConfigApplicationContext workspaceTools(boolean sandboxEnabled) {
        var app = new AnnotationConfigApplicationContext();
        app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("workspace-test", Map.of(
            "assistant.sandbox.workspace-root", root.toString(), "assistant.sandbox.enabled", sandboxEnabled)));
        app.registerBean(ObjectMapper.class, () -> new ObjectMapper());
        app.register(DefaultToolRegistry.class, DefaultToolExecutor.class,
            com.aiassistant.observability.TaskTelemetry.class);
        app.scan("com.aiassistant.sandbox", "com.aiassistant.tools.filesystem");
        app.refresh();
        return app;
    }

    private static ExecutionContext newExecution(String cwd) {
        return new ExecutionContext(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "1".repeat(32),
            UUID.randomUUID(), cwd, Instant.now().plusSeconds(45));
    }

    private Path createWorkingDirectory(ExecutionContext context) throws Exception {
        Path directory = Files.createDirectories(root.resolve(context.getOwnerId().toString())
            .resolve(context.getWorkspaceId().toString()).resolve(context.getCwd()));
        if (directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxrwxrwx"));
        }
        return directory;
    }
}
