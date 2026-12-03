package com.aiassistant.agent;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.tool.Tool;
import com.aiassistant.contracts.tool.ToolDefinition;
import com.aiassistant.contracts.tool.ToolExecutionContext;
import com.aiassistant.contracts.tool.ToolRegistry;
import com.aiassistant.contracts.tool.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.WeakHashMap;

@Component
public class DefaultToolRegistry implements ToolRegistry {
    private final Map<String, Tool> registered = new LinkedHashMap<>();
    private final Map<ExecutionContext, Map<String, Tool>> snapshots = new WeakHashMap<>();

    public DefaultToolRegistry(List<Tool> tools) {
        tools.forEach(this::register);
    }

    @Override
    public synchronized void register(Tool tool) {
        ToolDefinition definition = Objects.requireNonNull(tool.definition(), "definition");
        if (registered.containsKey(definition.getName())) {
            throw new ContractException(new ErrorInfo(ErrorCode.CONFLICT,
                    "Tool name is already registered", false));
        }
        ToolArgumentsSchema.checkDefinition(definition.getParameters());
        registered.put(definition.getName(), new RegisteredTool(definition, tool));
    }

    @Override
    public List<ToolDefinition> definitions(ExecutionContext context) {
        return snapshot(context).values().stream().map(Tool::definition).toList();
    }

    @Override
    public Optional<Tool> find(String name, ExecutionContext context) {
        return Optional.ofNullable(snapshot(context).get(name));
    }

    private synchronized Map<String, Tool> snapshot(ExecutionContext context) {
        // Callers reuse the trusted execution context throughout the task.
        return snapshots.computeIfAbsent(Objects.requireNonNull(context, "context"),
                key -> new LinkedHashMap<>(registered));
    }

    private record RegisteredTool(ToolDefinition definition, Tool delegate) implements Tool {
        @Override
        public ToolResult execute(JsonNode arguments, ToolExecutionContext context) {
            return delegate.execute(arguments, context);
        }
    }
}
