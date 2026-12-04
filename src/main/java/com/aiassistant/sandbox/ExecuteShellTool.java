package com.aiassistant.sandbox;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.system.ExecutionRequest;
import com.aiassistant.contracts.system.Platform;
import com.aiassistant.contracts.system.SandboxExecutor;
import com.aiassistant.contracts.system.ShellType;
import com.aiassistant.contracts.tool.Tool;
import com.aiassistant.contracts.tool.ToolDefinition;
import com.aiassistant.contracts.tool.ToolExecutionContext;
import com.aiassistant.contracts.tool.ToolResult;
import com.aiassistant.contracts.tool.ToolStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
final class ExecuteShellTool implements Tool {
    private static final int DEFAULT_TIMEOUT_SECONDS = 30;

    private final SandboxExecutor sandbox;
    private final Platform platform;
    private final ObjectMapper json;
    private final ToolDefinition definition;

    @Autowired
    ExecuteShellTool(SandboxExecutor sandbox, ObjectMapper json) {
        this(sandbox, json, Platform.LINUX);
    }

    ExecuteShellTool(SandboxExecutor sandbox, ObjectMapper json, Platform platform) {
        this.sandbox = sandbox;
        this.platform = platform;
        this.json = json;
        var schema = json.createObjectNode().put("type", "object").put("additionalProperties", false);
        schema.putArray("required").add("command");
        var properties = schema.putObject("properties");
        properties.putObject("command").put("type", "string").put("description", "Shell command or script");
        properties.putObject("shell").put("type", "string")
            .put("description", "bash (default) or powershell (PowerShell 7)");
        properties.putObject("cwd").put("type", "string")
            .put("description", "Directory relative to the workspace root. Defaults to the task directory.");
        properties.putObject("timeoutSeconds").put("type", "integer")
            .put("minimum", 1).put("maximum", DockerSandboxExecutor.MAX_TIMEOUT_SECONDS)
            .put("description", "Time limit in seconds. Defaults to 30.");
        definition = new ToolDefinition("execute_shell", "Run a shell command in a workspace sandbox", schema);
    }

    @Override
    public ToolDefinition definition() {
        return definition;
    }

    @Override
    public ToolResult execute(JsonNode arguments, ToolExecutionContext context) {
        var execution = context.getExecution();
        ShellType shell = switch (arguments.path("shell").asText("bash")) {
            case "bash" -> ShellType.BASH;
            case "powershell" -> ShellType.POWERSHELL;
            default -> throw new ContractException(new ErrorInfo(ErrorCode.INVALID_ARGUMENT,
                "Shell must be bash or powershell", false));
        };
        var request = new ExecutionRequest(platform, shell, arguments.get("command").textValue(),
            arguments.path("cwd").asText(execution.getCwd()),
            Duration.ofSeconds(arguments.path("timeoutSeconds").asInt(DEFAULT_TIMEOUT_SECONDS)));
        var result = sandbox.execute(request, execution);
        JsonNode data = json.valueToTree(result);
        if (result.isTimedOut()) {
            return new ToolResult(ToolStatus.ERROR, data,
                new ErrorInfo(ErrorCode.TIMEOUT, "Sandbox command timed out", false), result.isOutputTruncated());
        }
        if (result.getExitCode() != 0) {
            return new ToolResult(ToolStatus.ERROR, data,
                new ErrorInfo(ErrorCode.TOOL_FAILED, "Sandbox command exited with a nonzero status", false),
                result.isOutputTruncated());
        }
        return new ToolResult(ToolStatus.SUCCESS, data, null, result.isOutputTruncated());
    }
}
