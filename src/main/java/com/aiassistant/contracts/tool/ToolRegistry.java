package com.aiassistant.contracts.tool;

import java.util.List;
import java.util.Optional;
import com.aiassistant.contracts.common.ExecutionContext;

public interface ToolRegistry {
    void register(Tool tool);
    List<ToolDefinition> definitions(ExecutionContext context);
    Optional<Tool> find(String name, ExecutionContext context);
}
