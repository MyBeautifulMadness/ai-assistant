package com.aiassistant.mcp;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.mcp.*;
import com.aiassistant.contracts.tool.ToolExecutionContext;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

public final class StdioMcpClient implements McpClient {
    private static final String VERSION = "2025-03-26";
    private static final int MAX_FRAME = 1024 * 1024;
    private final ObjectMapper json;
    private final String serverId;
    private final List<String> command;
    private final Map<String, String> environment;
    private final Duration timeout;
    private final ExecutorService io = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
    private volatile boolean closed;
    private Process process;
    private InputStream input;
    private OutputStream output;
    private volatile McpServerInfo server;
    private long sequence;

    public StdioMcpClient(ObjectMapper json, String serverId, List<String> command, Duration timeout) {
        this(json, serverId, command, timeout, Map.of());
    }

    static StdioMcpClient github(ObjectMapper json, String token, Duration timeout) {
        if (token.isBlank()) throw new IllegalArgumentException("GitHub MCP token is missing");
        // GitHub MCP Server v2.4.1. Pass the secret only to this pinned image, never on the command line.
        return new StdioMcpClient(json, "github", List.of(
            "docker", "run", "--rm", "-i", "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges",
            "-e", "GITHUB_PERSONAL_ACCESS_TOKEN",
            "ghcr.io/github/github-mcp-server@sha256:7eae7f2c66ead4304e5695676cdcb17469fbf3eaa557c1fcb664adb934af7bf6",
            "stdio", "--read-only", "--tools", "list_branches,list_commits,get_latest_release"),
            timeout, Map.of("GITHUB_PERSONAL_ACCESS_TOKEN", token.strip()));
    }

    private StdioMcpClient(ObjectMapper json, String serverId, List<String> command, Duration timeout,
            Map<String, String> environment) {
        if (serverId.isBlank() || command.isEmpty() || command.getFirst().isBlank()
                || timeout.isNegative() || timeout.isZero()) throw new IllegalArgumentException("Invalid MCP settings");
        this.json = json.copy().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).disable(SerializationFeature.INDENT_OUTPUT);
        this.serverId = serverId;
        this.command = List.copyOf(command);
        this.environment = environment;
        this.timeout = timeout;
    }

    @Override
    public McpServerInfo initialize() {
        return run(null, () -> {
            if (server != null) {
                if (!process.isAlive()) throw unavailable();
                return server;
            }
            start();
            var params = json.createObjectNode().put("protocolVersion", VERSION);
            params.putObject("capabilities");
            params.putObject("clientInfo").put("name", "ai-assistant").put("version", "0.1");
            var result = request("initialize", params);
            if (!VERSION.equals(result.path("protocolVersion").textValue()) || !result.at("/capabilities/tools").isObject())
                throw protocol();
            var info = result.path("serverInfo");
            var negotiated = new McpServerInfo(serverId, VERSION, string(info, "name"), string(info, "version"));
            send(message().put("method", "notifications/initialized"));
            server = negotiated;
            return server;
        });
    }

    private synchronized void start() throws IOException {
        if (closed) throw unavailable();
        var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        // Configured executable and arguments are trusted. Do not forward backend credentials.
        var allowed = Set.of("PATH", "SYSTEMROOT", "WINDIR", "TMP", "TEMP", "TMPDIR", "LANG");
        var env = builder.environment();
        env.keySet().removeIf(k -> !allowed
            .contains(k.toUpperCase(Locale.ROOT)));
        env.putAll(environment);
        process = builder.start();
        input = new BufferedInputStream(process.getInputStream());
        output = process.getOutputStream();
    }

    @Override
    public List<McpToolDefinition> listTools() {
        requireReady();
        return run(null, () -> {
            var tools = new ArrayList<McpToolDefinition>();
            var names = new HashSet<String>();
            var cursors = new HashSet<String>();
            var params = json.createObjectNode();
            do {
                var page = request("tools/list", params);
                if (!page.path("tools").isArray()) throw protocol();
                for (var tool : page.get("tools")) {
                    String name = string(tool, "name");
                    var schema = tool.path("inputSchema");
                    if (!names.add(name) || !"object".equals(schema.path("type").textValue())
                            || (tool.has("description") && !tool.get("description").isTextual())) throw protocol();
                    tools.add(new McpToolDefinition(name, tool.path("description").textValue(), schema));
                    if (tools.size() > 4096) throw protocol();
                }
                if (!page.has("nextCursor")) break;
                String cursor = string(page, "nextCursor");
                if (!cursors.add(cursor) || cursors.size() >= 256) throw protocol();
                params.put("cursor", cursor);
            } while (true);
            return List.copyOf(tools);
        });
    }

    @Override
    public McpCallResult callTool(String name, JsonNode arguments, ToolExecutionContext context) {
        if (name == null || name.isBlank() || arguments == null || !arguments.isObject())
            throw failure(ErrorCode.INVALID_ARGUMENT, "Invalid MCP tool call");
        var params = json.createObjectNode().put("name", name);
        params.set("arguments", arguments.deepCopy());
        requireReady();
        return run(context.getExecution().getDeadline(), () -> {
            var result = request("tools/call", params);
            if (!result.path("content").isArray() || (result.has("structuredContent") && !result.get("structuredContent").isObject())
                    || (result.has("isError") && !result.get("isError").isBoolean()))
                throw protocol();
            for (var item : result.get("content")) {
                String type = string(item, "type");
                if (type.equals("text") && !item.path("text").isTextual()) throw protocol();
            }
            return new McpCallResult(result.get("content"), result.get("structuredContent"), result.path("isError").asBoolean());
        });
    }

    private JsonNode request(String method, ObjectNode params) throws IOException {
        long id = ++sequence;
        send(message().put("method", method).put("id", id).set("params", params));
        while (true) {
            JsonNode reply = frame();
            if (!"2.0".equals(reply.path("jsonrpc").textValue())) throw protocol();
            if (reply.has("method")) {
                String incoming = string(reply, "method");
                if (reply.has("result") || reply.has("error")) throw protocol();
                if (!reply.has("id")) continue;
                if (!reply.get("id").isIntegralNumber() && !reply.get("id").isTextual()) throw protocol();
                var response = message();
                response.set("id", reply.get("id"));
                if (incoming.equals("ping")) response.putObject("result");
                else response.putObject("error").put("code", -32601).put("message", "Method not supported");
                send(response);
                continue;
            }
            if (!reply.path("id").isIntegralNumber() || !reply.get("id").canConvertToLong()
                    || reply.get("id").longValue() != id) throw protocol();
            if (reply.has("error")) {
                var error = reply.get("error");
                if (reply.has("result") || !error.path("code").isIntegralNumber() || !error.path("message").isTextual())
                    throw protocol();
                if (server == null) throw protocol();
                throw new RpcError();
            }
            if (!reply.path("result").isObject()) throw protocol();
            return reply.get("result");
        }
    }

    private ObjectNode message() { return json.createObjectNode().put("jsonrpc", "2.0"); }

    private void send(JsonNode message) throws IOException {
        byte[] bytes = json.writeValueAsBytes(message);
        if (bytes.length > MAX_FRAME) throw failure(ErrorCode.OUTPUT_LIMIT, "MCP request exceeds frame limit");
        output.write(bytes);
        output.write(10);
        output.flush();
    }

    private JsonNode frame() throws IOException {
        var bytes = new ByteArrayOutputStream();
        for (int b; (b = input.read()) != -1;) {
            if (b == 10) {
                try {
                    var line = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray()));
                    var value = json.readTree(line.toString());
                    if (value == null || !value.isObject()) throw protocol();
                    return value;
                } catch (JsonProcessingException | CharacterCodingException e) { throw protocol(); }
            }
            if (bytes.size() >= MAX_FRAME) throw protocol();
            bytes.write(b);
        }
        throw unavailable();
    }

    private <T> T run(Instant deadline, Callable<T> operation) {
        Instant end = Instant.now().plus(timeout);
        boolean taskLimit = deadline != null && !deadline.isAfter(end);
        if (taskLimit) end = deadline;
        final Instant until = end;
        var expired = failure(taskLimit ? ErrorCode.DEADLINE_EXCEEDED : ErrorCode.TIMEOUT, "MCP operation timed out");
        if (!Instant.now().isBefore(end)) throw expired;
        var started = new java.util.concurrent.atomic.AtomicBoolean();
        Future<T> work;
        try {
            work = io.submit(() -> {
                if (!started.compareAndSet(false, true) || closed) throw unavailable();
                if (!Instant.now().isBefore(until)) throw expired;
                try { return operation.call(); }
                catch (IOException e) { abort(); throw unavailable(); }
                catch (ContractException e) {
                    if (!(e instanceof RpcError)) abort();
                    throw e;
                }
            });
        } catch (RejectedExecutionException e) { throw unavailable(); }
        try {
            return work.get(Duration.between(Instant.now(), end).toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            if (started.getAndSet(true)) abort(); else work.cancel(false);
            throw expired;
        } catch (InterruptedException e) {
            if (started.getAndSet(true)) abort(); else work.cancel(false);
            Thread.currentThread().interrupt();
            throw failure(ErrorCode.INTERRUPTED, "MCP operation interrupted");
        } catch (CancellationException e) { throw unavailable(); }
        catch (ExecutionException e) {
            if (e.getCause() instanceof ContractException failure) throw failure;
            throw unavailable();
        }
    }

    private void requireReady() {
        if (server == null) throw failure(ErrorCode.MCP_UNAVAILABLE, "Initialize MCP client first");
    }

    @Override
    public void close() {
        Process child;
        synchronized (this) {
            if (closed) return;
            closed = true;
            child = process;
            if (child != null) io.submit(() -> { output.close(); return null; });
            io.shutdown();
        }
        try {
            if (child != null) child.waitFor(300, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            abort();
        }
    }

    private synchronized void abort() {
        closed = true;
        for (var pending : io.shutdownNow()) if (pending instanceof Future<?> f) f.cancel(false);
        if (process != null && process.isAlive()) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.toHandle().destroyForcibly();
        }
    }

    // A valid JSON-RPC error ends its request but leaves the stream synchronized.
    private static final class RpcError extends ContractException {
        RpcError() { super(new ErrorInfo(ErrorCode.MCP_PROTOCOL_ERROR, "Server rejected MCP request", false)); }
    }

    private static String string(JsonNode node, String key) {
        String value = node.path(key).textValue();
        if (value == null || value.isBlank()) throw protocol();
        return value;
    }
    private static ContractException protocol() { return failure(ErrorCode.MCP_PROTOCOL_ERROR, "Invalid MCP exchange"); }
    private static ContractException unavailable() { return failure(ErrorCode.MCP_UNAVAILABLE, "MCP server unavailable"); }
    private static ContractException failure(ErrorCode code, String message) {
        return new ContractException(new ErrorInfo(code, message, false));
    }
}
