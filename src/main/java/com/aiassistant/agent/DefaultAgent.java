package com.aiassistant.agent;

import com.aiassistant.contracts.agent.Agent;
import com.aiassistant.contracts.agent.AgentRequest;
import com.aiassistant.contracts.agent.AgentResult;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.ChatRequest;
import com.aiassistant.contracts.llm.ChatResponse;
import com.aiassistant.contracts.llm.FinishReason;
import com.aiassistant.contracts.llm.LlmClient;
import com.aiassistant.contracts.llm.Message;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.contracts.llm.ToolCall;
import com.aiassistant.contracts.memory.ContextManager;
import com.aiassistant.contracts.memory.ContextRequest;
import com.aiassistant.contracts.memory.PreparedContext;
import com.aiassistant.contracts.tool.ToolExecutor;
import com.aiassistant.contracts.tool.ToolRegistry;
import com.aiassistant.contracts.tool.ToolResult;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

@Component
@Lazy // The backend can start before the ContextManager and worker are integrated.
public class DefaultAgent implements Agent {
    private final LlmClient llm;
    private final ContextManager contextManager;
    private final ToolRegistry toolRegistry;
    private final ToolExecutor toolExecutor;
    private final ObjectMapper json;
    private final String model;
    private final int windowTokens;
    private final int reservedOutputTokens;
    private final int maxIterations;

    public DefaultAgent(LlmClient llm, ContextManager contextManager, ToolRegistry toolRegistry,
            ToolExecutor toolExecutor, ObjectMapper json,
            @Value("${assistant.llm.chat-model}") String model,
            @Value("${assistant.llm.window-tokens}") int windowTokens,
            @Value("${assistant.llm.reserved-output-tokens}") int reservedOutputTokens,
            @Value("${assistant.llm.max-iterations}") int maxIterations) {
        if (model.isBlank() || reservedOutputTokens < 1 || windowTokens <= reservedOutputTokens
                || maxIterations < 1) {
            throw new IllegalArgumentException("Invalid agent configuration");
        }
        this.llm = llm;
        this.contextManager = contextManager;
        this.toolRegistry = toolRegistry;
        this.toolExecutor = toolExecutor;
        this.json = json;
        this.model = model;
        this.windowTokens = windowTokens;
        this.reservedOutputTokens = reservedOutputTokens;
        this.maxIterations = maxIterations;
    }

    @Override
    public AgentResult run(AgentRequest request) {
        ExecutionContext execution = request.getContext();
        checkDeadline(execution);
        contextManager.begin(request);
        ContextRequest contextRequest = new ContextRequest(model, toolRegistry.definitions(execution),
                windowTokens, reservedOutputTokens);
        int nextIndex = 1;

        for (int iteration = 0; iteration < maxIterations; iteration++) {
            checkDeadline(execution);
            PreparedContext prepared = contextManager.prepare(contextRequest, execution);
            checkDeadline(execution);
            ChatRequest chat = new ChatRequest(model, prepared.getMessages(), contextRequest.getTools(),
                    reservedOutputTokens);
            ChatResponse response = llm.chat(chat, execution);
            checkDeadline(execution);
            validateResponse(response);
            Message assistant = response.getMessage();
            contextManager.append(assistant, nextIndex++, execution);
            if (response.getFinishReason() == FinishReason.STOP) {
                checkDeadline(execution);
                return new AgentResult(assistant.getContent(), iteration + 1);
            }

            for (ToolCall call : assistant.getToolCalls()) {
                checkDeadline(execution);
                ToolResult result = toolExecutor.execute(call, execution);
                Message toolMessage = new Message(Role.TOOL, serialize(result), List.of(), call.getId());
                contextManager.append(toolMessage, nextIndex++, execution);
            }
        }
        checkDeadline(execution);
        throw failure(ErrorCode.ITERATION_LIMIT, "Agent reached the chat iteration limit");
    }

    private static void validateResponse(ChatResponse response) {
        Message message = response.getMessage();
        boolean validFinish = switch (response.getFinishReason()) {
            case STOP -> message.getToolCalls().isEmpty()
                    && message.getContent() != null && !message.getContent().isBlank();
            case TOOL_CALLS -> !message.getToolCalls().isEmpty()
                    && message.getToolCalls().stream().noneMatch(call -> call.getId().isBlank());
            case LENGTH, CONTENT_FILTER, OTHER -> false;
        };
        if (message.getRole() != Role.ASSISTANT || !validFinish) {
            throw failure(ErrorCode.LLM_PROTOCOL_ERROR, "Model did not return a valid answer or tool calls");
        }
    }

    private String serialize(ToolResult result) {
        try {
            return json.writeValueAsString(result);
        } catch (JsonProcessingException e) {
            throw failure(ErrorCode.INTERNAL_ERROR, "Could not serialize tool result");
        }
    }

    private static void checkDeadline(ExecutionContext context) {
        if (!Instant.now().isBefore(context.getDeadline())) {
            throw failure(ErrorCode.DEADLINE_EXCEEDED, "Task deadline exceeded");
        }
    }

    private static ContractException failure(ErrorCode code, String message) {
        return new ContractException(new ErrorInfo(code, message, false));
    }
}
