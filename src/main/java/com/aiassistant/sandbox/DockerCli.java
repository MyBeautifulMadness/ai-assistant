package com.aiassistant.sandbox;

import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
final class DockerCli {
    private static final int OUTPUT_LIMIT = 32 * 1024;
    private static final String LOCAL_HOST =
        System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows")
            ? "npipe:////./pipe/docker_engine" : "unix:///var/run/docker.sock";

    Result run(Path config, List<String> arguments, byte[] stdin, Duration timeout)
            throws IOException, InterruptedException {
        if (timeout.isNegative() || timeout.isZero()) {
            return Result.timeout();
        }
        long end = System.nanoTime() + timeout.toNanos();
        List<String> command = new ArrayList<>(List.of("docker", "--config", config.toString(), "--host", LOCAL_HOST));
        command.addAll(arguments);
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.environment().remove("DOCKER_CONTEXT");
        builder.environment().remove("DOCKER_HOST");
        builder.environment().remove("DOCKER_API_VERSION");
        Process process = builder.start();

        CapturedOutput stdout = new CapturedOutput();
        CapturedOutput stderr = new CapturedOutput();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var readStdout = workers.submit(() -> { stdout.read(process.getInputStream()); return null; });
            var readStderr = workers.submit(() -> { stderr.read(process.getErrorStream()); return null; });
            workers.submit(() -> sendInput(process.getOutputStream(), stdin));
            try {
                if (!process.waitFor(remaining(end), TimeUnit.NANOSECONDS)) {
                    return Result.timeout();
                }
                readStdout.get(remaining(end), TimeUnit.NANOSECONDS);
                readStderr.get(remaining(end), TimeUnit.NANOSECONDS);
                return new Result(process.exitValue(), stdout.text(), stderr.text(), stdout.truncated || stderr.truncated);
            } catch (TimeoutException ex) {
                return Result.timeout();
            } catch (ExecutionException ex) {
                throw new IOException("Unable to read Docker output");
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
            }
        }
    }

    private static long remaining(long end) {
        return Math.max(0, end - System.nanoTime());
    }

    private static void sendInput(OutputStream pipe, byte[] input) {
        try (pipe) {
            if (input != null) {
                pipe.write(input);
            }
        } catch (IOException ex) {
            // A process that exits early can close its stdin before consuming it.
        }
    }

    record Result(Integer exitCode, String stdout, String stderr, boolean truncated) {
        static Result timeout() {
            return new Result(null, "", "", false);
        }

        boolean timedOut() {
            return exitCode == null;
        }

        boolean succeeded() {
            return !timedOut() && exitCode == 0;
        }
    }

    private static final class CapturedOutput {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private boolean truncated;

        void read(InputStream pipe) throws IOException {
            try (pipe) {
                byte[] buffer = new byte[4096];
                for (int count; (count = pipe.read(buffer)) != -1; ) {
                    int kept = Math.min(count, OUTPUT_LIMIT - bytes.size());
                    bytes.write(buffer, 0, kept);
                    truncated |= kept < count;
                }
            }
        }

        String text() {
            return bytes.toString(StandardCharsets.UTF_8);
        }
    }
}
