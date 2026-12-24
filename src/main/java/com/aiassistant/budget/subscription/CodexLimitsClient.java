package com.aiassistant.budget.subscription;

import com.aiassistant.budget.subscription.SubscriptionLimits.Window;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;

import static java.nio.charset.StandardCharsets.UTF_8;

@Component
class CodexLimitsClient {
    private static final Set<String> ALLOWED_ENV = Set.of("USERPROFILE", "USERNAME", "HOME", "LOCALAPPDATA",
            "APPDATA", "SYSTEMROOT", "WINDIR", "TEMP", "TMP", "HOMEDRIVE", "HOMEPATH", "COMSPEC");
    private final String executable;
    private final ObjectMapper json;

    CodexLimitsClient(@Value("${assistant.subscription.codex-executable:}") String executable, ObjectMapper json) {
        this.executable = executable;
        this.json = json;
    }

    boolean enabled() {
        return !executable.isBlank();
    }

    record Reading(String plan, Window fiveHour, Window weekly) {}

    Reading read() throws IOException {
        Path binary = Path.of(executable);
        if (!binary.isAbsolute() || !Files.isRegularFile(binary) || !Files.isExecutable(binary)) {
            throw new IOException("Codex executable unavailable");
        }
        // No shell, project configuration, IDE runtime, application secrets or model invocation.
        var builder = new ProcessBuilder(binary.toString(), "app-server")
                .directory(binary.getParent().toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = builder.environment();
        env.keySet().removeIf(k -> !ALLOWED_ENV.contains(k.toUpperCase(Locale.ROOT)));
        env.put("PATH", env.containsKey("SystemRoot") ? env.get("SystemRoot") + "\\System32" : "/usr/bin:/bin");
        Process process = builder.start();
        Thread timeout = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(10_000);
                process.destroyForcibly();
            } catch (InterruptedException done) {
                Thread.currentThread().interrupt();
            }
        });
        try (var in = process.inputReader(UTF_8); var out = process.outputWriter(UTF_8)) {
            return exchange(in, out);
        } finally {
            timeout.interrupt();
            try {
                if (!process.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)) process.destroyForcibly();
            } catch (InterruptedException stopped) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
    }

    Reading exchange(BufferedReader in, BufferedWriter out) throws IOException {
        out.write("""
                {"id":1,"method":"initialize","params":{"clientInfo":{"name":"ai_assistant_limits","version":"1.0"}}}
                """);
        out.flush();
        result(in, 1);
        out.write("""
                {"method":"initialized","params":{}}
                {"id":2,"method":"account/rateLimits/read"}
                """);
        out.flush();
        JsonNode response = result(in, 2);
        JsonNode bucket = response.path("rateLimitsByLimitId").path("codex");
        if (!bucket.isObject()) bucket = response.path("rateLimits");
        if (!bucket.isObject() || !"codex".equals(bucket.path("limitId").asText("codex"))) {
            throw new IOException("No Codex limit bucket");
        }
        Window fiveHour = window(bucket, 300);
        Window weekly = window(bucket, 10080);
        if (fiveHour == null && weekly == null) throw new IOException("No supported windows");
        String plan = bucket.path("planType").asText("");
        return new Reading(plan.matches("[a-z_]{1,32}") ? plan : null, fiveHour, weekly);
    }

    private JsonNode result(BufferedReader in, int id) throws IOException {
        for (int i = 0; i < 64; i++) {
            String line = in.readLine();
            if (line == null || line.length() > 262144) break;
            JsonNode msg = json.readTree(line);
            if (msg.path("id").asInt(-1) != id || msg.has("method")) continue;
            if (!msg.path("result").isObject()) break;
            return msg.path("result");
        }
        throw new IOException("Missing Codex RPC result");
    }

    private static Window window(JsonNode bucket, int minutes) throws IOException {
        for (String name : new String[] {"primary", "secondary"}) {
            var value = bucket.path(name);
            if (value.path("windowDurationMins").asInt(-1) != minutes) continue;
            var used = value.path("usedPercent");
            if (!used.isIntegralNumber() || !used.canConvertToInt() || used.intValue() < 0 || used.intValue() > 100) {
                throw new IOException("Invalid Codex percentage");
            }
            var reset = value.path("resetsAt");
            if (reset.isMissingNode() || reset.isNull()) return new Window(used.intValue(), null);
            if (!reset.isIntegralNumber() || !reset.canConvertToLong() || reset.longValue() < 1
                    || reset.longValue() > 253402300799L) throw new IOException("Invalid reset time");
            return new Window(used.intValue(), Instant.ofEpochSecond(reset.longValue()));
        }
        return null;
    }
}
