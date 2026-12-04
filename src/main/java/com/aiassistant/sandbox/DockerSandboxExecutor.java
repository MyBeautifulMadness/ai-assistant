package com.aiassistant.sandbox;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.system.ExecutionRequest;
import com.aiassistant.contracts.system.ExecutionResult;
import com.aiassistant.contracts.system.Platform;
import com.aiassistant.contracts.system.SandboxExecutor;
import com.aiassistant.contracts.system.ShellType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

@Component
final class DockerSandboxExecutor implements SandboxExecutor {
    static final String IMAGE =
        "docker.io/library/bash:5.2@sha256:2cf7ddaf5f6369c16a0359e3bd48e54ada211a2e4e90d87532ad2958d642bdd5";
    static final String POWERSHELL_IMAGE =
        "mcr.microsoft.com/powershell:7.4-ubuntu-22.04@sha256:62300a213a9293916333df2b014cd3a8f22fb0b0b65f2bb446aaf436bcf8c868";
    private static final String WORKSPACE = "/workspace";
    private static final String BASH = "/usr/local/bin/bash";
    // An empty IFS and disabled globbing preserve the script as one argument without
    // embedded double quotes in the Windows Docker CLI command line.
    private static final String BOOTSTRAP =
        "IFS= read -r -d '' script || exit 1; IFS=; set -f; exec /usr/local/bin/bash --noprofile --norc -c $script </dev/null";
    // Read one line so execution does not depend on Docker forwarding an EOF.
    private static final String POWERSHELL_BOOTSTRAP =
        "$ErrorActionPreference = 'Stop'; "
        + "$script = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String([Console]::ReadLine())); "
        + "& ([ScriptBlock]::Create($script)); if ($null -ne $LASTEXITCODE) { exit $LASTEXITCODE }";
    private static final int MAX_COMMAND_BYTES = 16 * 1024;
    static final int MAX_TIMEOUT_SECONDS = 120;
    static final String TASK_LABEL = "com.aiassistant.sandbox.task";
    private static final Duration MAX_TIMEOUT = Duration.ofSeconds(MAX_TIMEOUT_SECONDS);
    private static final Duration CLEANUP_TIMEOUT = Duration.ofSeconds(5);
    private static final Logger LOG = LoggerFactory.getLogger(DockerSandboxExecutor.class);

    private final WorkspacePaths paths;
    private final DockerCli docker;
    private final boolean enabled;
    private final String user;

    DockerSandboxExecutor(WorkspacePaths paths, DockerCli docker,
            @Value("${assistant.sandbox.enabled:false}") boolean enabled,
            @Value("${assistant.sandbox.user-id:1000}") int uid,
            @Value("${assistant.sandbox.group-id:1000}") int gid) {
        if (uid <= 0 || gid <= 0) {
            throw new IllegalArgumentException("Sandbox needs a non-root user and group");
        }
        this.paths = paths;
        this.docker = docker;
        this.enabled = enabled;
        this.user = uid + ":" + gid;
    }

    @Override
    public ExecutionResult execute(ExecutionRequest request, ExecutionContext context) {
        synchronized (paths) {
            return executeInWorkspace(request, context);
        }
    }

    private ExecutionResult executeInWorkspace(ExecutionRequest request, ExecutionContext context) {
        long started = System.nanoTime();
        Instant now = Instant.now();
        if (Thread.currentThread().isInterrupted()) {
            throw failure(ErrorCode.INTERRUPTED, "Sandbox execution interrupted");
        }
        if (!now.isBefore(context.getDeadline())) {
            throw failure(ErrorCode.DEADLINE_EXCEEDED, "Task deadline exceeded");
        }
        if (!enabled) {
            throw unavailable("Docker sandbox is disabled");
        }
        if (request.getPlatform() != Platform.LINUX) {
            throw failure(ErrorCode.UNSUPPORTED_PLATFORM, "Docker sandbox requires Linux containers");
        }
        ShellType shell = request.getShell();
        byte[] script = scriptBytes(request.getCommand(), shell);
        WorkspacePaths.WorkingDirectory directory = paths.workingDirectory(context, request.getCwd());

        Duration timeout = minimum(request.getTimeout(), MAX_TIMEOUT);
        long end = started + minimum(timeout, Duration.between(now, context.getDeadline())).toNanos();

        Path configParent = null;
        try {
            configParent = Files.createTempDirectory("assistant-sandbox-");
            // An isolated Docker config keeps local proxy settings and credentials out of the container.
            return runContainer(configParent.resolve("cli"), directory, context.getTaskId(), shell, script, end, started);
        } catch (IOException ex) {
            throw unavailable("Unable to communicate with the local Docker sandbox");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw failure(ErrorCode.INTERRUPTED, "Sandbox execution interrupted");
        } finally {
            if (configParent != null) {
                try {
                    Files.deleteIfExists(configParent);
                } catch (IOException ex) {
                    LOG.warn("Unable to remove the temporary sandbox client directory");
                }
            }
        }
    }

    private ExecutionResult runContainer(Path config, WorkspacePaths.WorkingDirectory directory, UUID taskId,
            ShellType shell, byte[] script, long end, long started) throws IOException, InterruptedException {
        if (end - System.nanoTime() <= 0) {
            return timedOut(started);
        }
        String name = "ai-assistant-sandbox-" + UUID.randomUUID();
        boolean confirmed = false;
        try {
            var create = run(config, createCommand(name, directory, taskId, shell), null, end);
            if (create.timedOut()) {
                return timedOut(started);
            }
            if (!create.succeeded()) {
                throw unavailable("Docker could not create the sandbox container");
            }
            confirmed = true;
            var attached = run(config, List.of("container", "start", "--attach", "--interactive", name), script, end);
            if (attached.timedOut()) {
                return timedOut(started);
            }
            var state = run(config, List.of("container", "inspect",
                "--format={{.State.Status}}:{{.State.ExitCode}}:{{if .State.Error}}error{{end}}", name), null, end);
            if (state.timedOut()) {
                return timedOut(started);
            }
            if (!state.succeeded() || !state.stdout().strip().equals("exited:" + attached.exitCode() + ":")) {
                throw unavailable("Docker could not confirm the sandbox command completed");
            }
            return new ExecutionResult(attached.exitCode(), attached.stdout(), attached.stderr(), false,
                attached.truncated(), elapsedMillis(started));
        } finally {
            remove(config, name, confirmed);
        }
    }

    private DockerCli.Result run(Path config, List<String> args, byte[] input, long end)
            throws IOException, InterruptedException {
        return docker.run(config, args, input, Duration.ofNanos(end - System.nanoTime()));
    }

    private void remove(Path config, String name, boolean confirmed) {
        boolean interrupted = Thread.interrupted();
        try {
            var removed = docker.run(config,
                List.of("container", "rm", "--force", "--volumes", name), null, CLEANUP_TIMEOUT);
            if (confirmed && !removed.succeeded() && !removed.stderr().contains("No such container")) {
                throw cleanupFailure(name);
            }
        } catch (IOException ex) {
            if (confirmed) {
                throw cleanupFailure(name);
            }
        } catch (InterruptedException ex) {
            interrupted = true;
            if (confirmed) {
                throw cleanupFailure(name);
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static ContractException cleanupFailure(String name) {
        LOG.warn("Docker did not confirm removal of sandbox container {}", name);
        return unavailable("Docker could not confirm sandbox cleanup");
    }

    private List<String> createCommand(String name, WorkspacePaths.WorkingDirectory directory, UUID taskId,
            ShellType shell) {
        String source = "source=" + directory.workspace();
        if (source.indexOf(',') >= 0 || source.indexOf('"') >= 0 || source.indexOf('\n') >= 0 || source.indexOf('\r') >= 0) {
            source = '"' + source.replace("\"", "\"\"") + '"';
        }
        String mount = "type=bind," + source + ",target=" + WORKSPACE + ",bind-recursive=disabled";
        String cwd = directory.relativePath().isEmpty() ? WORKSPACE : WORKSPACE + "/" + directory.relativePath();
        var command = new ArrayList<>(List.of("container", "create", "--name", name,
            "--label", TASK_LABEL + "=" + taskId, "--pull=never", "--interactive",
            "--network=none", "--ipc=none", "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges=true",
            "--user=" + user, "--cpus=1", "--memory=128m", "--memory-swap=128m", "--pids-limit=64",
            "--log-driver=none", "--no-healthcheck", "--mount", mount, "--workdir", cwd));
        command.addAll(switch (shell) {
            case BASH -> List.of("--entrypoint", BASH, IMAGE, "--noprofile", "--norc", "-c", BOOTSTRAP);
            case POWERSHELL -> List.of("--tmpfs", "/tmp:rw,noexec,nosuid,nodev,size=16m,mode=1777",
                "--env", "HOME=/tmp", "--env", "POWERSHELL_TELEMETRY_OPTOUT=1",
                "--entrypoint", "/opt/microsoft/powershell/7/pwsh", POWERSHELL_IMAGE,
                "-NoLogo", "-NoProfile", "-NonInteractive", "-Command", POWERSHELL_BOOTSTRAP);
        });
        return command;
    }

    private static byte[] scriptBytes(String command, ShellType shell) {
        if (command.isBlank() || command.length() > MAX_COMMAND_BYTES || command.indexOf('\0') >= 0) {
            throw failure(ErrorCode.INVALID_ARGUMENT, "Invalid sandbox command");
        }
        byte[] bytes = command.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_COMMAND_BYTES) {
            throw failure(ErrorCode.INVALID_ARGUMENT, "Sandbox command is too long");
        }
        return switch (shell) {
            case BASH -> Arrays.copyOf(bytes, bytes.length + 1);
            case POWERSHELL -> (Base64.getEncoder().encodeToString(bytes) + "\n").getBytes(StandardCharsets.US_ASCII);
        };
    }

    private static ExecutionResult timedOut(long start) {
        return new ExecutionResult(null, "", "", true, false, elapsedMillis(start));
    }

    private static Duration minimum(Duration first, Duration second) {
        return first.compareTo(second) <= 0 ? first : second;
    }

    private static long elapsedMillis(long start) {
        return Duration.ofNanos(System.nanoTime() - start).toMillis();
    }

    private static ContractException unavailable(String message) {
        return failure(ErrorCode.SANDBOX_UNAVAILABLE, message);
    }

    private static ContractException failure(ErrorCode code, String message) {
        return new ContractException(new ErrorInfo(code, message, false));
    }
}
