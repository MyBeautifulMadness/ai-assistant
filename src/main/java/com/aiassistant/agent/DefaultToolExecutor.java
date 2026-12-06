package com.aiassistant.agent;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.ToolCall;
import com.aiassistant.contracts.tool.Tool;
import com.aiassistant.contracts.tool.ToolExecutionContext;
import com.aiassistant.contracts.tool.ToolExecutor;
import com.aiassistant.contracts.tool.ToolRegistry;
import com.aiassistant.contracts.tool.ToolResult;
import com.aiassistant.contracts.tool.ToolStatus;
import com.aiassistant.observability.TaskTelemetry;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import io.opentelemetry.api.trace.SpanKind;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;

@Component
public class DefaultToolExecutor implements ToolExecutor {
    private final ToolRegistry registry;
    private final ObjectReader argumentsReader;
    private final TaskTelemetry telemetry;

    public DefaultToolExecutor(ToolRegistry registry, ObjectMapper mapper) {
        this(registry, mapper, TaskTelemetry.local());
    }

    @Autowired
    public DefaultToolExecutor(ToolRegistry registry, ObjectMapper mapper, TaskTelemetry telemetry) {
        this.registry = registry;
        this.telemetry = telemetry;
        argumentsReader = mapper.readerFor(JsonNode.class)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }

    @Override
    public ToolResult execute(ToolCall call, ExecutionContext context) {
        UUID invocationId = UUID.randomUUID();
        try (var operation = telemetry.start("tool.execute", SpanKind.INTERNAL, context)) {
            operation.field("tool_invocation_id", invocationId.toString());
            try {
                ToolResult result = execute(call, context, invocationId, operation);
                if (result.getError() == null) {
                    operation.success();
                } else {
                    operation.failure(result.getError().getCode());
                }
                return result;
            } catch (ContractException failure) {
                operation.failure(failure.getError().getCode());
                throw failure;
            }
        }
    }

    private ToolResult execute(ToolCall call, ExecutionContext context, UUID invocationId,
            TaskTelemetry.Operation operation) {
        checkDeadline(context);
        Tool tool = registry.find(call.getName(), context).orElse(null);
        if (tool == null) {
            return error(ErrorCode.UNKNOWN_TOOL, "Tool is not registered for this task");
        }
        operation.field("tool_name", tool.definition().getName());

        JsonNode arguments;
        try {
            arguments = argumentsReader.readValue(call.getArguments());
        } catch (JsonProcessingException e) {
            return error(ErrorCode.INVALID_ARGUMENT, "Tool arguments contain invalid JSON");
        }
        if (!ToolArgumentsSchema.accepts(tool.definition().getParameters(), arguments)) {
            return error(ErrorCode.INVALID_ARGUMENT, "Tool arguments do not match the schema");
        }

        checkDeadline(context);
        ToolResult result;
        try {
            result = tool.execute(arguments, new ToolExecutionContext(context, call.getId(), invocationId));
        } catch (ContractException e) {
            if (isTerminal(e.getError().getCode())) {
                throw e;
            }
            result = new ToolResult(ToolStatus.ERROR, null, e.getError(), false);
        } catch (RuntimeException e) {
            result = error(ErrorCode.TOOL_FAILED, "Tool execution failed");
        }
        checkDeadline(context);
        if (result == null) {
            return error(ErrorCode.TOOL_FAILED, "Tool did not return a result");
        }
        if (result.getError() != null && isTerminal(result.getError().getCode())) {
            throw new ContractException(result.getError());
        }
        return result;
    }

    private static void checkDeadline(ExecutionContext context) {
        if (!Instant.now().isBefore(context.getDeadline())) {
            throw new ContractException(new ErrorInfo(ErrorCode.DEADLINE_EXCEEDED,
                    "Task deadline exceeded", false));
        }
    }

    private static boolean isTerminal(ErrorCode code) {
        return code == ErrorCode.DEADLINE_EXCEEDED || code == ErrorCode.BUDGET_EXCEEDED;
    }

    private static ToolResult error(ErrorCode code, String message) {
        return new ToolResult(ToolStatus.ERROR, null, new ErrorInfo(code, message, false), false);
    }
}
