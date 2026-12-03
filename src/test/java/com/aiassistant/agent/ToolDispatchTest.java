package com.aiassistant.agent;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.ToolCall;
import com.aiassistant.contracts.tool.Tool;
import com.aiassistant.contracts.tool.ToolDefinition;
import com.aiassistant.contracts.tool.ToolExecutionContext;
import com.aiassistant.contracts.tool.ToolResult;
import com.aiassistant.contracts.tool.ToolStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ToolDispatchTest {
    private final ObjectMapper json = new ObjectMapper();
    private final Tool tool = mock(Tool.class);
    private final ExecutionContext context = contextWithDeadline(Instant.now().plusSeconds(60));
    private DefaultToolRegistry registry;
    private DefaultToolExecutor executor;

    @BeforeEach
    void setUp() throws Exception {
        when(tool.definition()).thenReturn(new ToolDefinition("echo", "Echo text", json.readTree("""
                {"type":"object","properties":{"text":{"type":"string"},
                "counts":{"type":"array","items":{"type":"integer"}}},
                "required":["text"],"additionalProperties":false}
                """)));
        registry = new DefaultToolRegistry(List.of(tool));
        executor = new DefaultToolExecutor(registry, json);
    }

    @Test
    void dispatchesWithTrustedContextAndUniqueInvocationId() throws Exception {
        JsonNode arguments = json.readTree("{\"text\":\"hello\",\"counts\":[1,2]}");
        ToolResult expected = new ToolResult(ToolStatus.SUCCESS, arguments, null, false);
        when(tool.execute(any(), any())).thenReturn(expected);
        var call = new ToolCall("call-1", "echo", arguments.toString());

        assertEquals(List.of(tool.definition()), registry.definitions(context));
        assertSame(expected, executor.execute(call, context));
        assertSame(expected, executor.execute(call, context));

        var invocations = org.mockito.ArgumentCaptor.forClass(ToolExecutionContext.class);
        verify(tool, times(2)).execute(eq(arguments), invocations.capture());
        var contexts = invocations.getAllValues();
        for (var invocation : contexts) {
            assertSame(context, invocation.getExecution());
            assertEquals("call-1", invocation.getToolCallId());
        }
        assertNotEquals(contexts.get(0).getToolInvocationId(), contexts.get(1).getToolInvocationId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{", "null", "[]", "{}", "{\"text\":1}", "{\"text\":null}",
            "{\"text\":\"x\",\"counts\":[1.5]}", "{\"text\":\"x\",\"extra\":true}",
            "{\"text\":\"x\",\"text\":\"y\"}", "{\"text\":\"x\"} {}"})
    void rejectsInvalidArguments(String arguments) {
        ToolResult result = executor.execute(new ToolCall("call-1", "echo", arguments), context);
        assertEquals(ToolStatus.ERROR, result.getStatus());
        assertEquals(ErrorCode.INVALID_ARGUMENT, result.getError().getCode());
        verify(tool, never()).execute(any(), any());
    }

    @Test
    void reportsUnknownToolAndKeepsTaskSnapshotStable() throws Exception {
        registry.definitions(context);
        var newTool = mock(Tool.class);
        var definition = new ToolDefinition("later", "Later tool", json.readTree("{\"type\":\"object\"}"));
        when(newTool.definition()).thenReturn(definition);
        registry.register(newTool);

        ToolResult result = executor.execute(new ToolCall("call-1", "later", "{}"), context);
        assertEquals(ErrorCode.UNKNOWN_TOOL, result.getError().getCode());
        assertFalse(registry.definitions(context).contains(definition));
        assertTrue(registry.definitions(contextWithDeadline(context.getDeadline())).contains(definition));
        verify(newTool, never()).execute(any(), any());
    }

    @Test
    void rejectsDuplicateNamesAndUnsupportedSchemas() throws Exception {
        assertEquals(ErrorCode.CONFLICT,
                assertThrows(ContractException.class, () -> registry.register(tool)).getError().getCode());
        var unsupported = mock(Tool.class);
        when(unsupported.definition()).thenReturn(new ToolDefinition("unsupported", "Unsupported schema",
                json.readTree("{\"type\":\"object\",\"properties\":{\"x\":{\"type\":\"string\",\"minLength\":1}}}")));
        assertEquals(ErrorCode.INVALID_ARGUMENT,
                assertThrows(ContractException.class, () -> registry.register(unsupported)).getError().getCode());
        assertEquals(List.of(tool.definition()), registry.definitions(context));
    }

    @Test
    void preservesControlledErrorsAndSanitizesUnexpectedFailures() {
        var denial = new ErrorInfo(ErrorCode.ACCESS_DENIED, "Access denied", false);
        when(tool.execute(any(), any())).thenThrow(new ContractException(denial))
                .thenThrow(new IllegalStateException("private implementation details"));
        var call = new ToolCall("call-1", "echo", "{\"text\":\"x\"}");

        assertSame(denial, executor.execute(call, context).getError());
        ErrorInfo error = executor.execute(call, context).getError();
        assertEquals(ErrorCode.TOOL_FAILED, error.getCode());
        assertEquals("Tool execution failed", error.getMessage());
    }

    @Test
    void expiredTaskDoesNotInvokeTool() {
        var expired = contextWithDeadline(Instant.EPOCH);
        var call = new ToolCall("call-1", "echo", "{\"text\":\"x\"}");
        assertEquals(ErrorCode.DEADLINE_EXCEEDED,
                assertThrows(ContractException.class, () -> executor.execute(call, expired)).getError().getCode());
        verify(tool, never()).execute(any(), any());
    }

    private static ExecutionContext contextWithDeadline(Instant deadline) {
        return new ExecutionContext(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "a".repeat(32), UUID.randomUUID(), ".", deadline);
    }
}
