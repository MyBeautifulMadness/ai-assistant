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
import com.aiassistant.contracts.system.ExecutionResult;
import com.aiassistant.contracts.system.Platform;
import com.aiassistant.contracts.system.SandboxExecutor;
import com.aiassistant.contracts.system.ShellType;
import com.aiassistant.support.ContractFakes;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doAnswer;

@EnabledOnOs(OS.WINDOWS)
@EnabledIfEnvironmentVariable(named = "RUN_WINDOWS_SANDBOX_TESTS", matches = "true")
class WindowsSandboxSmokeTest {
    private static final String VERIFY_WINDOWS = """
        $ErrorActionPreference = 'Stop'
        if (-not $IsWindows -or $PSVersionTable.PSVersion.Major -lt 7) { exit 1 }
        if (Test-Path -LiteralPath '..\\host-only.txt') { exit 2 }
        Set-Content -LiteralPath 'result.txt' -Value 'windows-ok' -NoNewline
        [Console]::Write((Get-Content -LiteralPath 'result.txt' -Raw) + ' ' + $PSVersionTable.PSVersion)
        """;
    private static final String WAIT_FOR_TIMEOUT = """
        Set-Content -LiteralPath 'started.txt' -Value 'ready' -NoNewline
        Start-Sleep -Seconds 30
        Set-Content -LiteralPath 'late.txt' -Value 'late'
        """;

    @TempDir
    Path root;

    @Test
    void agentReceivesWindowsPowerShellOutputAndTimeout() throws Exception {
        var json = new ObjectMapper();
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Files.writeString(root.resolve("host-only.txt"), "outside workspace");
        String powerShellHome = System.getenv("WINDOWS_SANDBOX_PWSH_HOME");
        assertThat(powerShellHome).as("WINDOWS_SANDBOX_PWSH_HOME").isNotBlank();
        var powerShell = Path.of(powerShellHome).toRealPath();
        assertThat(powerShell.resolve("pwsh.exe")).isRegularFile();

        try (var sandbox = new WindowsSandbox(json, workspace)) {
            sandbox.start(powerShell);
            var execution = new ExecutionContext(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "1".repeat(32), UUID.randomUUID(), ".", Instant.now().plusSeconds(120));
            var shell = new ExecuteShellTool(sandbox, json, Platform.WINDOWS);
            var registry = new DefaultToolRegistry(List.of(shell));
            var executor = new DefaultToolExecutor(registry, json);
            var calls = List.of(call(json, "windows", VERIFY_WINDOWS, 30),
                call(json, "timeout", WAIT_FOR_TIMEOUT, 5));
            var llm = ContractFakes.llm(
                new ChatResponse(new Message(Role.ASSISTANT, null, calls, null),
                    FinishReason.TOOL_CALLS, null, "assistant-chat"),
                new ChatResponse(new Message(Role.ASSISTANT, "Done", List.of(), null),
                    FinishReason.STOP, null, "assistant-chat"));
            var history = new ArrayList<>(List.of(new Message(Role.USER, "Verify Windows PowerShell", List.of(), null)));
            var context = ContractFakes.context(history);
            doAnswer(invocation -> {
                history.add(invocation.getArgument(0));
                return null;
            }).when(context).append(any(), anyInt(), same(execution));
            var agent = new DefaultAgent(llm, context, registry, executor, json, "assistant-chat", 8192, 1024, 3);

            assertThat(agent.run(new AgentRequest(execution, "Verify Windows PowerShell")).getAnswer())
                .isEqualTo("Done");

            var success = toolResult(json, history.get(2), "windows");
            assertThat(success.path("status").asText()).as(success.toString()).isEqualTo("SUCCESS");
            assertThat(success.at("/data/stdout").asText()).startsWith("windows-ok 7.");
            assertThat(success.at("/data/exitCode").asInt(-1)).isZero();
            var timeout = toolResult(json, history.get(3), "timeout");
            assertThat(timeout.at("/error/code").asText()).as(timeout.toString()).isEqualTo(ErrorCode.TIMEOUT.name());
            assertThat(timeout.at("/data/timedOut").asBoolean()).isTrue();
            assertThat(Files.readString(workspace.resolve("result.txt"))).isEqualTo("windows-ok");
            assertThat(Files.readString(workspace.resolve("started.txt"))).isEqualTo("ready");
            assertThat(workspace.resolve("late.txt")).doesNotExist();
            assertThat(sandbox.running()).isFalse();
        }
    }

    private static ToolCall call(ObjectMapper json, String id, String command, int timeout) {
        var arguments = json.createObjectNode().put("shell", "powershell").put("command", command)
            .put("timeoutSeconds", timeout);
        return new ToolCall(id, "execute_shell", arguments.toString());
    }

    private static JsonNode toolResult(ObjectMapper json, Message message, String id) throws IOException {
        assertThat(message.getRole()).isEqualTo(Role.TOOL);
        assertThat(message.getToolCallId()).isEqualTo(id);
        return json.readTree(message.getContent());
    }

    // Test adapter for two fixed scripts in a disposable guest. The app uses the Docker sandbox.
    private static final class WindowsSandbox implements SandboxExecutor, AutoCloseable {
        private static final Duration CLI_TIMEOUT = Duration.ofSeconds(30);
        private static final String RUN_SCRIPT = """
            Set-Location -LiteralPath 'C:\\B06Workspace'
            & 'C:\\B06Runtime\\pwsh.exe' -NoProfile -NonInteractive -ExecutionPolicy RemoteSigned -File .\\command.ps1 >stdout.txt 2>stderr.txt
            exit $LASTEXITCODE
            """;

        private final String id = UUID.randomUUID().toString();
        private final ObjectMapper json;
        private final Path workspace;
        private final Path cliOutput;

        WindowsSandbox(ObjectMapper json, Path workspace) {
            this.json = json;
            this.workspace = workspace;
            this.cliOutput = workspace.resolveSibling("wsb-cli.log");
        }

        void start(Path powerShell) throws Exception {
            Files.writeString(workspace.resolve("run.ps1"), RUN_SCRIPT);
            var config = """
                <Configuration>
                  <Networking>Disable</Networking><VGpu>Disable</VGpu>
                  <ClipboardRedirection>Disable</ClipboardRedirection>
                  <PrinterRedirection>Disable</PrinterRedirection>
                  <VideoInput>Disable</VideoInput><AudioInput>Disable</AudioInput>
                  <MappedFolders>
                    <MappedFolder><HostFolder>%s</HostFolder><SandboxFolder>C:\\B06Runtime</SandboxFolder><ReadOnly>true</ReadOnly></MappedFolder>
                    <MappedFolder><HostFolder>%s</HostFolder><SandboxFolder>C:\\B06Workspace</SandboxFolder><ReadOnly>false</ReadOnly></MappedFolder>
                  </MappedFolders>
                </Configuration>
                """.formatted(xmlPath(powerShell), xmlPath(workspace)).replace("\n", "");
            var result = cli(Duration.ofSeconds(75), "start", "--id", id, "--config", config);
            assertThat(result).as("Windows Sandbox start result").isNotNull();
            assertThat(result.path("Id").asText()).isEqualToIgnoringCase(id);
        }

        @Override
        public ExecutionResult execute(ExecutionRequest request, ExecutionContext context) {
            assertThat(request.getPlatform()).isEqualTo(Platform.WINDOWS);
            assertThat(request.getShell()).isEqualTo(ShellType.POWERSHELL);
            assertThat(request.getCwd()).isEqualTo(".");
            assertThat(request.getCommand()).isIn(VERIFY_WINDOWS, WAIT_FOR_TIMEOUT);
            long start = System.nanoTime();
            try {
                Files.writeString(workspace.resolve("command.ps1"), request.getCommand());
                var result = cli(request.getTimeout(), "exec", "--id", id, "--run-as", "System", "--command",
                    "C:\\B06Runtime\\pwsh.exe -NoProfile -NonInteractive -ExecutionPolicy RemoteSigned -File C:\\B06Workspace\\run.ps1");
                if (result == null) {
                    close();
                    return new ExecutionResult(null, "", "", true, false, elapsedMillis(start));
                }
                assertThat(result.path("ExitCode").isIntegralNumber()).as(result.toString()).isTrue();
                return new ExecutionResult(result.path("ExitCode").intValue(),
                    Files.readString(workspace.resolve("stdout.txt")), Files.readString(workspace.resolve("stderr.txt")),
                    false, false, elapsedMillis(start));
            } catch (IOException | InterruptedException ex) {
                if (ex instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                throw new AssertionError("Windows Sandbox test command failed", ex);
            }
        }

        boolean running() throws IOException, InterruptedException {
            var result = cli(CLI_TIMEOUT, "list");
            assertThat(result).as("Windows Sandbox list result").isNotNull();
            return result.findValuesAsText("Id").stream().anyMatch(id::equalsIgnoreCase);
        }

        @Override
        public void close() throws IOException, InterruptedException {
            if (running()) {
                cli(CLI_TIMEOUT, "stop", "--id", id);
                assertThat(running()).as("disposable Windows Sandbox is stopped").isFalse();
            }
        }

        private JsonNode cli(Duration timeout, String... arguments) throws IOException, InterruptedException {
            var command = new ArrayList<>(List.of("wsb.exe", "--raw"));
            command.addAll(List.of(arguments));
            var process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(cliOutput.toFile()).start();
            try {
                if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                    return null;
                }
                var output = Files.readString(cliOutput);
                assertThat(process.exitValue()).as(output).isZero();
                return output.isBlank() ? json.nullNode() : json.readTree(output);
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                    process.waitFor(5, TimeUnit.SECONDS);
                }
            }
        }

        private static String xmlPath(Path path) {
            return path.toString().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        }

        private static long elapsedMillis(long start) {
            return Duration.ofNanos(System.nanoTime() - start).toMillis();
        }
    }
}
