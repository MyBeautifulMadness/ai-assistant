package com.aiassistant.sandbox;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.system.ExecutionRequest;
import com.aiassistant.contracts.system.Platform;
import com.aiassistant.contracts.system.SandboxExecutor;
import com.aiassistant.contracts.system.ShellType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DockerSandboxExecutorTest {
    @TempDir
    Path root;
    private final UUID owner = UUID.randomUUID();
    private final UUID workspaceId = UUID.randomUUID();
    private Path workspace;
    private final DockerCli docker = mock(DockerCli.class);
    private WorkspacePaths paths;
    private DockerSandboxExecutor sandbox;

    @BeforeEach
    void setup() throws IOException {
        workspace = Files.createDirectories(root.resolve(owner.toString()).resolve(workspaceId.toString())).toRealPath();
        paths = new WorkspacePaths(root);
        sandbox = new DockerSandboxExecutor(paths, docker, true, 1001, 1002);
    }

    @Test
    void loadsAsASpringBeanWithTheSandboxOffByDefault() {
        new ApplicationContextRunner()
            .withUserConfiguration(WorkspacePaths.class, DockerCli.class, DockerSandboxExecutor.class)
            .withPropertyValues("assistant.sandbox.workspace-root=" + root)
            .run(application -> {
                assertThat(application).hasSingleBean(SandboxExecutor.class);
                var failure = assertThrows(ContractException.class, () -> application.getBean(SandboxExecutor.class)
                    .execute(request("printf hello", "."), context(owner, Instant.now().plusSeconds(30))));
                assertThat(failure.getError().getCode()).isEqualTo(ErrorCode.SANDBOX_UNAVAILABLE);
            });
    }

    @Test
    void restrictsTheMountAndSendsShellTextOnlyToContainerStdin() throws Exception {
        Files.createDirectory(workspace.resolve("project files"));
        List<List<String>> commands = new ArrayList<>();
        String script = "printf 'inside container'";
        var execution = context(owner, Instant.now().plusSeconds(30));
        when(docker.run(any(Path.class), anyList(), nullable(byte[].class), any(Duration.class)))
            .thenAnswer(invocation -> {
                List<String> args = invocation.getArgument(1);
                commands.add(args);
                return switch (args.get(1)) {
                    case "create" -> {
                        assertThat(args).contains("--network=none", "--ipc=none", "--read-only", "--cap-drop=ALL",
                            "--security-opt=no-new-privileges=true", "--user=1001:1002", "--pull=never",
                            "--cpus=1", "--memory=128m", "--memory-swap=128m", "--pids-limit=64",
                            "--entrypoint", "/usr/local/bin/bash", DockerSandboxExecutor.IMAGE);
                        assertThat(args).noneMatch(arg -> arg.startsWith("--privileged"));
                        assertThat(args.get(args.indexOf("--label") + 1)).isEqualTo(
                            DockerSandboxExecutor.TASK_LABEL + "=" + execution.getTaskId());
                        assertThat(args.get(args.indexOf("--mount") + 1)).isEqualTo(
                            "type=bind,source=" + workspace + ",target=/workspace,bind-recursive=disabled");
                        assertThat(args.get(args.indexOf("--workdir") + 1)).isEqualTo("/workspace/project files");
                        assertThat(args).doesNotContain(script);
                        assertThat((byte[]) invocation.getArgument(2)).isNull();
                        yield ok("created");
                    }
                    case "start" -> {
                        byte[] input = invocation.getArgument(2);
                        assertThat(new String(input, StandardCharsets.UTF_8)).isEqualTo(script + '\0');
                        yield new DockerCli.Result(7, "stdout", "stderr", true);
                    }
                    case "inspect" -> ok("exited:7:\n");
                    case "rm" -> ok("removed");
                    default -> throw new AssertionError("Unexpected Docker command");
                };
            });

        var result = sandbox.execute(request(script, "project files"), execution);

        assertThat(result.getExitCode()).isEqualTo(7);
        assertThat(result.getStdout()).isEqualTo("stdout");
        assertThat(result.getStderr()).isEqualTo("stderr");
        assertThat(result.isOutputTruncated()).isTrue();
        assertThat(result.isTimedOut()).isFalse();
        String name = commands.getFirst().get(3);
        assertThat(commands.subList(1, 4)).allSatisfy(args -> assertThat(args.getLast()).isEqualTo(name));
        assertThat(commands.getLast()).containsExactly("container", "rm", "--force", "--volumes", name);
    }

    @Test
    void cleansUpAfterAnExecutionTimeout() throws Exception {
        List<String> operations = new ArrayList<>();
        when(docker.run(any(Path.class), anyList(), nullable(byte[].class), any(Duration.class)))
            .thenAnswer(invocation -> {
                List<String> args = invocation.getArgument(1);
                Duration timeout = invocation.getArgument(3);
                operations.add(args.get(1));
                return switch (args.get(1)) {
                    case "create", "rm" -> ok("");
                    case "start" -> {
                        assertThat(timeout).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(9));
                        yield DockerCli.Result.timeout();
                    }
                    default -> throw new AssertionError("Unexpected Docker command");
                };
            });

        var result = sandbox.execute(request("sleep 15", "."), context(owner, Instant.now().plusSeconds(9)));

        assertThat(result.isTimedOut()).isTrue();
        assertThat(result.getExitCode()).isNull();
        assertThat(operations).containsExactly("create", "start", "rm");
    }

    @Test
    void returnsSafeFailureWhenDockerIsUnavailable() throws Exception {
        when(docker.run(any(Path.class), anyList(), nullable(byte[].class), any(Duration.class)))
            .thenThrow(new IOException("sensitive workstation detail"));

        var failure = assertThrows(ContractException.class, () ->
            sandbox.execute(request("printf hello", "."), context(owner, Instant.now().plusSeconds(30))));

        assertThat(failure.getError().getCode()).isEqualTo(ErrorCode.SANDBOX_UNAVAILABLE);
        assertThat(failure).hasNoCause().hasMessageNotContaining("sensitive workstation detail");
    }

    @ParameterizedTest
    @ValueSource(strings = {"../outside", "/etc", "C:\\Windows", "C:relative", "some/../../other", "\\\\server\\share"})
    void rejectsPathsOutsideTheWorkspace(String cwd) {
        var failure = assertThrows(ContractException.class, () ->
            sandbox.execute(request("printf hello", cwd), context(owner, Instant.now().plusSeconds(30))));

        assertThat(failure.getError().getCode()).isEqualTo(ErrorCode.ACCESS_DENIED);
        verifyNoInteractions(docker);
    }

    @Test
    void rejectsLinkedWorkingDirectories() throws IOException {
        Path outside = Files.createDirectory(root.resolve("outside"));
        try {
            Files.createSymbolicLink(workspace.resolve("redirect"), outside);
        } catch (UnsupportedOperationException | IOException ex) {
            assumeTrue(false, "Creating symbolic links requires additional privileges on this host");
        }

        var failure = assertThrows(ContractException.class, () ->
            sandbox.execute(request("printf hello", "redirect"), context(owner, Instant.now().plusSeconds(30))));

        assertThat(failure.getError().getCode()).isEqualTo(ErrorCode.ACCESS_DENIED);
        verifyNoInteractions(docker);
    }

    @Test
    void rejectsAnotherOwnersWorkspace() {
        var failure = assertThrows(ContractException.class, () ->
            sandbox.execute(request("printf hello", "."), context(UUID.randomUUID(), Instant.now().plusSeconds(30))));

        assertThat(failure.getError().getCode()).isEqualTo(ErrorCode.ACCESS_DENIED);
        verifyNoInteractions(docker);
    }

    @Test
    void rejectsDisabledUnsupportedAndExpiredRequestsBeforeCallingDocker() {
        var disabled = new DockerSandboxExecutor(paths, docker, false, 1000, 1000);
        var activeContext = context(owner, Instant.now().plusSeconds(30));
        var windows = new ExecutionRequest(Platform.WINDOWS, ShellType.POWERSHELL, "Get-Date", ".", Duration.ofSeconds(10));

        assertThat(assertThrows(ContractException.class, () ->
            disabled.execute(request("printf hello", "."), activeContext)).getError().getCode())
            .isEqualTo(ErrorCode.SANDBOX_UNAVAILABLE);
        assertThat(assertThrows(ContractException.class, () ->
            sandbox.execute(windows, activeContext)).getError().getCode()).isEqualTo(ErrorCode.UNSUPPORTED_PLATFORM);
        assertThat(assertThrows(ContractException.class, () ->
            sandbox.execute(request("printf hello", "."), context(owner, Instant.EPOCH))).getError().getCode())
            .isEqualTo(ErrorCode.DEADLINE_EXCEEDED);
        verifyNoInteractions(docker);
    }

    private ExecutionContext context(UUID ownerId, Instant deadline) {
        return new ExecutionContext(ownerId, UUID.randomUUID(), UUID.randomUUID(), "1".repeat(32), workspaceId, ".", deadline);
    }

    private static ExecutionRequest request(String command, String cwd) {
        return new ExecutionRequest(Platform.LINUX, ShellType.BASH, command, cwd, Duration.ofSeconds(30));
    }

    private static DockerCli.Result ok(String stdout) {
        return new DockerCli.Result(0, stdout, "", false);
    }
}
