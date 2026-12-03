package com.aiassistant.agent;

import com.aiassistant.contracts.agent.AgentRequest;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.ChatRequest;
import com.aiassistant.contracts.llm.ChatResponse;
import com.aiassistant.contracts.llm.FinishReason;
import com.aiassistant.contracts.llm.LlmClient;
import com.aiassistant.contracts.llm.Message;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.contracts.llm.ToolCall;
import com.aiassistant.contracts.memory.ContextManager;
import com.aiassistant.contracts.memory.PreparedContext;
import com.aiassistant.contracts.tool.Tool;
import com.aiassistant.contracts.tool.ToolDefinition;
import com.aiassistant.contracts.tool.ToolResult;
import com.aiassistant.contracts.tool.ToolStatus;
import com.aiassistant.support.ContractFakes;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DefaultAgentTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ContextManager contextManager = mock(ContextManager.class);
    private final List<Message> history = new ArrayList<>();
    private final Tool echo = mock(Tool.class);
    private final ExecutionContext execution = executionWithDeadline(Instant.now().plusSeconds(60));
    private final AgentRequest request = new AgentRequest(execution, "Use echo");
    private DefaultToolRegistry registry;

    @BeforeEach
    void setUp() throws Exception {
        when(echo.definition()).thenReturn(new ToolDefinition("echo", "Echo arguments", json.readTree("""
                {"type":"object","properties":{"text":{"type":"string"}},
                "required":["text"],"additionalProperties":false}
                """)));
        when(echo.execute(any(), any())).thenAnswer(invocation ->
                new ToolResult(ToolStatus.SUCCESS, invocation.getArgument(0), null, false));
        registry = new DefaultToolRegistry(List.of(echo));

        doAnswer(invocation -> {
            AgentRequest task = invocation.getArgument(0);
            history.add(new Message(Role.USER, task.getText(), List.of(), null));
            return null;
        }).when(contextManager).begin(any());
        doAnswer(invocation -> {
            assertEquals(history.size(), invocation.getArgument(1, Integer.class).intValue());
            history.add(invocation.getArgument(0));
            return null;
        }).when(contextManager).append(any(), anyInt(), same(execution));
        when(contextManager.prepare(any(), same(execution)))
                .thenAnswer(invocation -> new PreparedContext(history, 100, false));
    }

    @Test
    void returnsTextOnFirstIteration() {
        var llm = ContractFakes.llm(stop("Hello"));

        var result = agent(llm, 1).run(request);

        assertEquals("Hello", result.getAnswer());
        assertEquals(1, result.getIterations());
        assertEquals(List.of(Role.USER, Role.ASSISTANT), history.stream().map(Message::getRole).toList());
        verify(echo, never()).execute(any(), any());
    }

    @Test
    void sendsCompleteToolGroupsInOrderAndContinuesAfterUnknownTool() throws Exception {
        ChatResponse first = calls(new ToolCall("one", "echo", "{\"text\":\"first\"}"));
        ChatResponse second = calls(new ToolCall("two", "missing", "{}"),
                new ToolCall("three", "echo", "{\"text\":\"last\"}"));
        var llm = ContractFakes.llm(first, second, stop("Done"));

        var result = agent(llm, 3).run(request);

        assertEquals("Done", result.getAnswer());
        assertEquals(3, result.getIterations());
        var requests = ArgumentCaptor.forClass(ChatRequest.class);
        verify(llm, times(3)).chat(requests.capture(), same(execution));
        var chats = requests.getAllValues();
        assertEquals(history.subList(0, 1), chats.get(0).getMessages());
        assertEquals(history.subList(0, 3), chats.get(1).getMessages());
        assertEquals(history.subList(0, 6), chats.get(2).getMessages());
        assertEquals("assistant-chat", chats.get(2).getModel());
        assertEquals(1024, chats.get(2).getMaxOutputTokens());
        assertEquals(List.of(echo.definition()), chats.get(2).getTools());
        assertSame(first.getMessage(), history.get(1));
        assertSame(second.getMessage(), history.get(3));
        assertToolMessage(2, "one", "SUCCESS");
        assertToolMessage(4, "two", "ERROR");
        assertToolMessage(5, "three", "SUCCESS");
        assertEquals("UNKNOWN_TOOL", json.readTree(history.get(4).getContent()).at("/error/code").asText());
        assertEquals("last", json.readTree(history.get(5).getContent()).at("/data/text").asText());
    }

    @Test
    void stopsAfterConfiguredNumberOfChatCalls() {
        var llm = ContractFakes.llm(calls(new ToolCall("one", "echo", "{\"text\":\"x\"}")));

        assertEquals(ErrorCode.ITERATION_LIMIT,
                assertThrows(ContractException.class, () -> agent(llm, 1).run(request)).getError().getCode());
        verify(llm).chat(any(), same(execution));
        assertEquals(List.of(Role.USER, Role.ASSISTANT, Role.TOOL),
                history.stream().map(Message::getRole).toList());
    }

    @Test
    void expiredTaskDoesNotStart() {
        var llm = ContractFakes.llm();
        var expired = new AgentRequest(executionWithDeadline(Instant.EPOCH), "Use echo");

        assertEquals(ErrorCode.DEADLINE_EXCEEDED,
                assertThrows(ContractException.class, () -> agent(llm, 1).run(expired)).getError().getCode());
        verify(contextManager, never()).begin(any());
        verify(llm, never()).chat(any(), any());
    }

    @ParameterizedTest
    @EnumSource(value = FinishReason.class, names = {"STOP", "LENGTH", "CONTENT_FILTER", "OTHER"})
    void rejectsIncompatibleFinishReasonBeforeWritingOrExecuting(FinishReason reason) {
        Message assistant = calls(new ToolCall("one", "echo", "{\"text\":\"x\"}")).getMessage();
        var llm = ContractFakes.llm(new ChatResponse(assistant, reason, null, "assistant-chat"));

        assertEquals(ErrorCode.LLM_PROTOCOL_ERROR,
                assertThrows(ContractException.class, () -> agent(llm, 1).run(request)).getError().getCode());
        assertEquals(1, history.size());
        verify(echo, never()).execute(any(), any());
    }

    @Test
    void failedResultAppendStopsRemainingCallsAndNextChat() {
        var failure = new IllegalStateException("Result append failed");
        doThrow(failure).when(contextManager).append(any(), eq(2), same(execution));
        var llm = ContractFakes.llm(calls(new ToolCall("one", "echo", "{\"text\":\"first\"}"),
                new ToolCall("two", "echo", "{\"text\":\"second\"}")));

        assertSame(failure, assertThrows(IllegalStateException.class, () -> agent(llm, 2).run(request)));
        verify(echo).execute(any(), any());
        verify(llm).chat(any(), same(execution));
    }

    private void assertToolMessage(int index, String callId, String status) throws Exception {
        Message message = history.get(index);
        assertEquals(Role.TOOL, message.getRole());
        assertEquals(callId, message.getToolCallId());
        assertEquals(status, json.readTree(message.getContent()).path("status").asText());
    }

    private DefaultAgent agent(LlmClient llm, int maxIterations) {
        return new DefaultAgent(llm, contextManager, registry, new DefaultToolExecutor(registry, json),
                json, "assistant-chat", 8192, 1024, maxIterations);
    }

    private static ChatResponse stop(String content) {
        return new ChatResponse(new Message(Role.ASSISTANT, content, List.of(), null),
                FinishReason.STOP, null, "assistant-chat");
    }

    private static ChatResponse calls(ToolCall... calls) {
        return new ChatResponse(new Message(Role.ASSISTANT, null, List.of(calls), null),
                FinishReason.TOOL_CALLS, null, "assistant-chat");
    }

    private static ExecutionContext executionWithDeadline(Instant deadline) {
        return new ExecutionContext(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "a".repeat(32), UUID.randomUUID(), ".", deadline);
    }
}
