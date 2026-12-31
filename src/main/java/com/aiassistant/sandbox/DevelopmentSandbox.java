package com.aiassistant.sandbox;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** A trusted entry point, immutable sources, writable scratch space only in the container. */
@Component
public final class DevelopmentSandbox {
    private final DockerCli docker;
    private final String image;

    DevelopmentSandbox(DockerCli docker, @Value("${assistant.project.development-image}") String image) {
        this.docker = docker;
        this.image = image;
    }

    public record Result(boolean passed, String log) {}

    public String inspect() {
        if (!image.matches("[a-z0-9][a-z0-9_./:-]{0,180}")) throw unavailable();
        try {
            var temp = Files.createTempDirectory("game-image-");
            try {
                var response = docker.run(temp.resolve("cli"), List.of("image", "inspect",
                        "--format={{.Id}}:{{.Config.Labels.assistant_checks}}", image),
                        null, Duration.ofSeconds(8));
                if (!response.succeeded() || !response.stdout().strip().matches("sha256:[a-f0-9]{64}:4")) throw unavailable();
                return response.stdout().strip().substring(0,71);
            } finally {
                clean(temp);
            }
        } catch (IOException e) {
            throw unavailable();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        }
    }

    public Result check(Map<String,String> sources, String digest, Instant deadline, boolean complete) {
        if (!digest.matches("sha256:[a-f0-9]{64}")) throw unavailable();
        String name = "assistant-dev-" + UUID.randomUUID();
        try {
            Path work = Files.createTempDirectory("game-check-");
            Path config = work.resolve("cli");
            try {
                Path src = Files.createDirectory(work.resolve("sources"));
                if (src.toString().contains(",") || src.toString().contains("\"")) throw unavailable();
                for (var file : sources.entrySet()) {
                    String path = file.getKey();
                    if (!path.matches("[A-Za-z0-9_./-]{1,166}") || path.contains("..") || path.startsWith("/")) throw unavailable();
                    Path dest = src.resolve(path).normalize();
                    if (!dest.startsWith(src)) throw unavailable();
                    Files.createDirectories(dest.getParent());
                    Files.writeString(dest, file.getValue(), StandardOpenOption.CREATE_NEW);
                }
                boolean coverage = complete && (sources.containsKey("scripts/collect-coverage.py")
                        || sources.containsKey("tests/prepare_admission_fixture.py") || sources.containsKey("tests/pr-admission.md"));
                var until = Instant.now().plusSeconds(complete ? 210 : 120);
                String phase = complete ? "final" : "partial";
                if (deadline.isBefore(until)) until = deadline;
                var args = List.of("run", "--rm", "--name", name, "--pull=never", "--network=none",
                        "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges=true", "--user=10001:10001",
                        "--cpus=2", "--memory=2g", "--memory-swap=2g", "--pids-limit=256", "--log-driver=none",
                        "--no-healthcheck", "--tmpfs=/tmp:rw,nosuid,nodev," + (coverage ? "exec" : "noexec") + ",size=1024m,mode=1777",
                        "--mount", "type=bind,source=" + src + ",target=/src,readonly,bind-recursive=disabled",
                        "--entrypoint=/bin/sh", digest, "/opt/checks/verify.sh", phase);
                var run = docker.run(config, args, null, Duration.between(Instant.now(), until));
                if (run.timedOut()) return new Result(false, "Локальная проверка превысила лимит времени.");
                if (run.exitCode() == 125 || run.exitCode() == 126 || run.exitCode() == 127) throw unavailable();
                if (run.succeeded()) {
                    boolean workflow=contains(sources,".github/workflows/");
                    boolean admission=workflow && run.stdout().strip().lines().reduce((a,b) -> b).orElse("")
                            .startsWith("verified " + phase + " syntax admission");
                    boolean python=sources.keySet().stream().anyMatch(path -> path.matches("tests/(?:.*/)?test[^/]*\\.py"));
                    String expected = "verified " + phase + " syntax"
                            + (admission ? " admission" : workflow ? " workflow" : "")
                            + (python ? " python" : "")
                            + (sources.containsKey("scripts/check-toolchain.ps1") ? " toolchain" : "")
                            + (complete || contains(sources, "game/Rules/") ? " rules" : "")
                            + (complete || contains(sources, "tests/Rules/") ? " xunit" : "")
                            + (complete || contains(sources, "game/Client/") ? " client godot"
                                + (sources.containsKey("tests/Client/check-scene.ps1") ? " scene" : "") : "");
                    String last = run.stdout().strip().lines().reduce((a,b) -> b).orElse("");
                    if (run.truncated() || !last.startsWith(expected)) throw unavailable();
                    String suffix = last.substring(expected.length());
                    boolean fixtures = sources.containsKey("tests/prepare_admission_fixture.py") || sources.containsKey("tests/pr-admission.md");
                    if (complete && (coverage || admission)) {
                        if (!suffix.matches(" coverage [1-9][0-9]*/[1-9][0-9]*" +
                                (fixtures ? " healthy=80/100 regression=79/100" : ""))) throw unavailable();
                    } else if (!suffix.isEmpty()) throw unavailable();
                    String summary = expected.substring(("verified " + phase + " ").length())
                            .replace("syntax","синтаксис").replace("toolchain","PowerShell (тестовые шаблоны)")
                            .replace("rules","Rules").replace("client godot","Client и Godot без окна")
                            .replace("xunit","xUnit").replace("scene","проверка сцены")
                            .replace("python","Python unittest").replace("workflow","структура GitHub Actions")
                            .replace("admission","GitHub Actions и 42 сценария допуска");
                    return new Result(true, (complete ? "Итоговая" : "Промежуточная") + " проверка пройдена · " + summary
                            + suffix.replace(" coverage ", " · покрытие "));
                }
                String log = (run.stdout() + "\n" + run.stderr()).replaceAll("[\\p{C}&&[^\\n]]", " ").strip();
                if (run.exitCode()==11 && log.contains("COVERAGE:")) log=log.substring(log.lastIndexOf("COVERAGE:"));
                return new Result(false, "Код " + run.exitCode() + " · " + log.substring(Math.max(0, log.length()-2400)));
            } finally {
                boolean interrupted = Thread.interrupted();
                try {
                    var removed = docker.run(config, List.of("rm","-f","-v",name), null, Duration.ofSeconds(10));
                    if (!removed.succeeded() && !removed.stderr().contains("No such container")) throw unavailable();
                } finally {
                    if (interrupted) Thread.currentThread().interrupt();
                    clean(work);
                }
            }
        } catch (IOException e) {
            throw unavailable();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        }
    }

    private static boolean contains(Map<String,String> sources, String directory) {
        return sources.keySet().stream().anyMatch(path -> path.startsWith(directory));
    }

    private static void clean(Path root) throws IOException {
        try (var files = Files.walk(root)) {
            for (var path : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    private static ContractException unavailable() {
        return new ContractException(new ErrorInfo(ErrorCode.SANDBOX_UNAVAILABLE, "Проверьте образ и доступ к Docker.", false));
    }
}
