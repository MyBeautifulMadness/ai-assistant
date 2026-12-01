package com.aiassistant.sandbox;

import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.system.ExecutionRequest;
import com.aiassistant.contracts.system.Platform;
import com.aiassistant.contracts.system.ShellType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "RUN_DOCKER_SANDBOX_TESTS", matches = "true")
class DockerSandboxSmokeTest {
    @TempDir
    Path root;

    @Test
    void runsLinuxBashAndWritesOnlyToTheDisposableWorkspace() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        Path workspace = Files.createDirectories(root.resolve(owner.toString()).resolve(workspaceId.toString()));
        if (workspace.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(workspace, PosixFilePermissions.fromString("rwxrwxrwx"));
        }
        Files.writeString(root.resolve("host-only.txt"), "not mounted");
        var sandbox = new DockerSandboxExecutor(new WorkspacePaths(root), new DockerCli(), true, 1000, 1000);
        var context = new ExecutionContext(owner, UUID.randomUUID(), UUID.randomUUID(), "1".repeat(32),
            workspaceId, ".", Instant.now().plusSeconds(45));
        var request = new ExecutionRequest(Platform.LINUX, ShellType.BASH, """
            set -e
            test "$PWD" = /workspace
            test "$(id -u)" -ne 0
            test ! -S /var/run/docker.sock
            test ! -e /workspace/../host-only.txt
            test ! -e /workspace/host-only.txt
            printf 'sandbox-ok' > result.txt
            printf 'sandbox-ok'
            """, ".", Duration.ofSeconds(30));

        var result = sandbox.execute(request, context);

        assertThat(result.isTimedOut()).isFalse();
        assertThat(result.getExitCode()).isZero();
        assertThat(result.getStdout()).isEqualTo("sandbox-ok");
        assertThat(Files.readString(workspace.resolve("result.txt"))).isEqualTo("sandbox-ok");
        assertThat(Files.readString(root.resolve("host-only.txt"))).isEqualTo("not mounted");
    }
}
