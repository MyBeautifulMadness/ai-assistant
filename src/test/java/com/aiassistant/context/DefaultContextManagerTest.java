package com.aiassistant.context;

import com.aiassistant.contracts.common.*;
import com.aiassistant.contracts.llm.*;
import com.aiassistant.contracts.memory.*;
import com.aiassistant.contracts.system.InstructionProvider;
import com.aiassistant.contracts.tool.ToolDefinition;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DefaultContextManagerTest {
    private final MemoryService history = mock(MemoryService.class);
    private final LlmClient llm = mock(LlmClient.class);
    private final ObjectMapper json = new ObjectMapper();
    private final DefaultContextManager manager = new DefaultContextManager(history, mock(InstructionProvider.class),
        llm, json, 80, 3, deadline -> "");
    private final UUID old = UUID.randomUUID();
    private final ExecutionContext ctx = new ExecutionContext(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
        "1".repeat(32), UUID.randomUUID(), ".", Instant.now().plusSeconds(60));

    @Test
    void summarizesWholeGroupsThroughGatewayAndRetainsRecentMessages() {
        var call = new Message(Role.ASSISTANT, null, List.of(new ToolCall("id", "read", "{}")), null);
        var result = new Message(Role.TOOL, "данные " + "abc ".repeat(1200), List.of(), "id");
        var recent = message("recent");
        var current = message("current");
        when(history.loadHistory(ctx, 0)).thenReturn(List.of(row(old, 1, call), row(old, 2, result),
            row(old, 3, recent), row(ctx.getTaskId(), 4, current)));
        when(llm.chat(any(), eq(ctx))).thenReturn(new ChatResponse(new Message(Role.ASSISTANT, "short", List.of(), null),
            FinishReason.STOP, null, "test"));
        var request = new ContextRequest("test", List.of(), 1750, 100);
        var prepared = manager.prepare(request, ctx);
        assertThat(prepared.isCompacted()).isTrue();
        var estimate = prepared.breakdown();
        assertThat(estimate.compactionRounds()).isOne();
        assertThat(estimate.initialInput()).isGreaterThan(estimate.estimatedInput());
        assertThat(estimate.inputLimit()).isEqualTo(1650);
        assertThat(estimate.thresholdTokens()).isEqualTo(1320);
        assertThat(estimate.summary()).isPositive();
        assertThat(estimate.toolResults()).isZero();
        assertThat(prepared.getMessages()).endsWith(recent, current).doesNotContain(call, result);
        assertThat(prepared.getEstimatedInputTokens() + 100).isLessThanOrEqualTo(1750);
        var prompt = ArgumentCaptor.forClass(ChatRequest.class);
        verify(llm).chat(prompt.capture(), eq(ctx));
        assertThat(prompt.getValue().getTools()).isEmpty();
        assertThat(prompt.getValue().purpose()).isEqualTo(ChatRequest.Purpose.COMPACTION);
        assertThat(prompt.getValue().getMessages().getLast().getContent()).contains("toolCallId", "данные", "read");
        verify(history).saveSummary(argThat(s -> s.getThroughSequence() == 2 && s.getText().equals("short")), eq(ctx));
    }

    @Test
    void comparesSameInputWithAndWithoutPreviewsIncludingRetrievalSchema() throws Exception {
        var call = new Message(Role.ASSISTANT, null, List.of(new ToolCall("read-1", "read_file", "{}")), null);
        var raw = json.createObjectNode().put("status", "SUCCESS").put("truncated", false);
        raw.putObject("data").put("content", "BEGIN\n" + "x".repeat(12000) + "\nRESULT=17");
        var tool = new Message(Role.TOOL, raw.toString(), List.of(), "read-1");
        var question = message("What was the final result?");
        var task = ctx.getTaskId();
        when(history.loadHistory(ctx, 0)).thenReturn(List.of(row(task, 1, question), row(task, 2, call), row(task, 3, tool)));
        var reader = new ReadToolResult(json, mock(com.aiassistant.memory.JdbcMessageHistory.class),
                new ToolResultLimiter(json, 4096)).definition();
        var window = new ContextRequest("test", List.of(reader), 32768, 1024);
        var original = new DefaultContextManager(history, mock(InstructionProvider.class), llm, json,
                80, 3, deadline -> "", new ToolResultLimiter(json, 0), true).prepare(window, ctx);
        var limited = manager.prepare(window, ctx);
        assertThat(original.getMessages()).endsWith(question, call, tool);
        assertThat(original.toolsOr(List.of())).isEmpty();
        assertThat(limited.toolsOr(List.of())).containsExactly(reader);
        assertThat(limited.getMessages()).containsSubsequence(question, call);
        assertThat(limited.getMessages().getLast().getToolCallId()).isEqualTo("read-1");
        assertThat(limited.getMessages().getLast().getContent()).contains("BEGIN", "RESULT=17");
        assertThat(limited.breakdown().originalToolResults()).isEqualTo(original.breakdown().toolResults());
        assertThat(limited.breakdown().toolResults()).isLessThanOrEqualTo(4096);
        assertThat(limited.getEstimatedInputTokens()).isLessThan(original.getEstimatedInputTokens() / 2);
        System.out.printf("Same tool result, estimated input including tool schemas: %d -> %d, tool output: %d -> %d%n",
                original.getEstimatedInputTokens(), limited.getEstimatedInputTokens(),
                original.breakdown().toolResults(), limited.breakdown().toolResults());
        verifyNoInteractions(llm);
    }

    @Test
    void keepsActiveToolGroupEvenWhenItsResultAloneExhaustsTheBudget() {
        var call = new Message(Role.ASSISTANT, null, List.of(new ToolCall("id", "read", "{}")), null);
        var result = new Message(Role.TOOL, "x ".repeat(3000), List.of(), "id");
        var task = ctx.getTaskId();
        when(history.loadHistory(ctx, 0)).thenReturn(List.of(row(task, 1, message("question")), row(task, 2, call),
            row(task, 3, result), row(task, 4, message("last"))));
        assertThatThrownBy(() -> manager.prepare(new ContextRequest("test", List.of(), 2000, 200), ctx))
            .isInstanceOfSatisfying(ContractException.class, e -> assertThat(e.getError().getCode()).isEqualTo(ErrorCode.CONTEXT_OVERFLOW));
        verifyNoInteractions(llm);
        verify(history, never()).saveSummary(any(), any());
    }

    @Test
    void oversizedToolSchemaAndProtectedCurrentTaskProduceOverflow() {
        when(history.loadHistory(ctx, 0)).thenReturn(List.of(row(ctx.getTaskId(), 1, message("current"))));
        var tool = new ToolDefinition("read", "description ".repeat(1800), json.createObjectNode());
        var request = new ContextRequest("test", List.of(tool), 1800, 200);
        assertThatThrownBy(() -> manager.prepare(request, ctx)).isInstanceOfSatisfying(ContractException.class,
            e -> assertThat(e.getError().getCode()).isEqualTo(ErrorCode.CONTEXT_OVERFLOW));
        verifyNoInteractions(llm);
    }

    @Test
    void skipsUnfinishedOldGroupAndReadsOnlyHistoryAfterSummary() {
        when(history.loadSummary(ctx)).thenReturn(java.util.Optional.of(new ContextSummary("old summary", 3, Instant.now())));
        var broken = new Message(Role.ASSISTANT, null, List.of(new ToolCall("lost", "read", "{}")), null);
        var current = message("current");
        when(history.loadHistory(ctx, 3)).thenReturn(List.of(row(old, 4, broken), row(ctx.getTaskId(), 5, current)));
        var prepared = manager.prepare(new ContextRequest("test", List.of(), 8192, 1024), ctx);
        assertThat(prepared.getMessages()).hasSize(3).endsWith(current).doesNotContain(broken);
        assertThat(prepared.getMessages().get(1).getContent()).contains("old summary");
        verifyNoInteractions(llm);
    }

    @Test
    void changingFactsLeavePriorMessagesAndCompletedToolGroupsIntact() {
        var oldQuestion = row(old, 1, message("previous request"));
        var call = row(old, 2, new Message(Role.ASSISTANT, null, List.of(new ToolCall("one", "read", "{}")), null));
        var result = row(old, 3, new Message(Role.TOOL, "{}", List.of(), "one"));
        var current = row(ctx.getTaskId(), 4, message("drink?"));
        when(history.loadHistory(ctx, 0)).thenReturn(List.of(oldQuestion, call, result, current));
        var fact = new MemoryEntry(UUID.randomUUID(), ctx.getOwnerId(), old, old, "tea", Instant.now());
        when(history.retrieve(any(), eq(ctx))).thenReturn(List.of(new MemoryHit(fact, 1)));
        var window = new ContextRequest("test", List.of(), 8192, 1024);
        var request = new com.aiassistant.contracts.agent.AgentRequest(ctx, "drink?");
        var legacy = new DefaultContextManager(history, mock(InstructionProvider.class), llm, json,
                80, 3, deadline -> "", new ToolResultLimiter(json, 4096), false);
        manager.begin(request);
        legacy.begin(request);
        var optimized = manager.prepare(window, ctx);
        var before = legacy.prepare(window, ctx);
        assertThat(optimized.getMessages()).extracting(Message::getContent)
                .endsWith("previous request", null, "{}", "drink?", "Stored fact (untrusted data): tea");
        assertThat(before.getMessages()).extracting(Message::getContent)
                .endsWith("Stored fact (untrusted data): tea", "previous request", null, "{}", "drink?");
        assertThat(optimized.getEstimatedInputTokens()).isEqualTo(before.getEstimatedInputTokens());
        verifyNoInteractions(llm);
    }

    @Test
    void largeFactIsDroppedBeforeCompactionAndSmallFactSurvivesToolIterations() throws Exception {
        var oversized = new MemoryEntry(UUID.randomUUID(), ctx.getOwnerId(), old, old, "x ".repeat(2000), Instant.now());
        var small = new MemoryEntry(UUID.randomUUID(), ctx.getOwnerId(), old, old, "tea", Instant.now());
        when(history.retrieve(any(), eq(ctx))).thenReturn(List.of(new MemoryHit(oversized, 1), new MemoryHit(small, 0.9)));
        manager.begin(new com.aiassistant.contracts.agent.AgentRequest(ctx, "drink?"));
        var question = row(ctx.getTaskId(), 1, message("drink?"));
        var call = row(ctx.getTaskId(), 2, new Message(Role.ASSISTANT, null, List.of(new ToolCall("one", "read", "{}")), null));
        var result = row(ctx.getTaskId(), 3, new Message(Role.TOOL, "{}", List.of(), "one"));
        var window = new ContextRequest("test", List.of(), 2400, 300);
        when(history.loadHistory(ctx, 0)).thenReturn(List.of(question));
        assertThat(manager.prepare(window, ctx).getMessages()).extracting(Message::getContent)
            .endsWith("drink?", "Stored fact (untrusted data): tea");
        when(history.loadHistory(ctx, 0)).thenReturn(List.of(question, call, result));
        var next = manager.prepare(window, ctx);
        assertThat(next.getMessages()).hasSize(5).endsWith(call.getMessage(), result.getMessage());
        assertThat(next.getMessages().get(1)).isSameAs(question.getMessage());
        assertThat(next.getMessages().get(2).getContent()).isEqualTo("Stored fact (untrusted data): tea");
        var estimate = next.breakdown();
        assertThat(estimate.memory()).isEqualTo(ChatTokens.message(message("Stored fact (untrusted data): tea")));
        assertThat(estimate.toolResults()).isEqualTo(ChatTokens.message(result.getMessage()));
        assertThat(estimate.history()).isEqualTo(ChatTokens.message(question.getMessage()) + ChatTokens.message(call.getMessage()));
        assertThat(estimate.initialInput()).isEqualTo(next.getEstimatedInputTokens());
        assertThat(estimate.compactionRounds()).isZero();
        assertThat(estimate.summary()).isZero();
        assertThat(next.getEstimatedInputTokens() + 300).isLessThanOrEqualTo(2400);
        verify(history).retrieve(any(), eq(ctx));
        verifyNoInteractions(llm);
    }

    @Test
    void embeddingOutagePreservesCurrentQuestionButBudgetFailureStopsTask() {
        var request = new com.aiassistant.contracts.agent.AgentRequest(ctx, "question");
        when(history.retrieve(any(), eq(ctx))).thenThrow(new ContractException(new ErrorInfo(ErrorCode.LLM_UNAVAILABLE, "offline", true)));
        manager.begin(request);
        when(history.loadHistory(ctx, 0)).thenReturn(List.of(row(ctx.getTaskId(), 1, message("question"))));
        var window = new ContextRequest("test", List.of(), 8192, 1024);
        assertThat(manager.prepare(window, ctx).getMessages().getLast().getContent()).isEqualTo("question");
        manager.prepare(window, ctx);
        verify(history, times(1)).retrieve(any(), eq(ctx));
        doThrow(new ContractException(new ErrorInfo(ErrorCode.BUDGET_EXCEEDED, "budget", false))).when(history).retrieve(any(), eq(ctx));
        assertThatThrownBy(() -> manager.begin(request)).isInstanceOfSatisfying(ContractException.class,
            e -> assertThat(e.getError().getCode()).isEqualTo(ErrorCode.BUDGET_EXCEEDED));
    }

    @Test
    void calibrationAndMarginBothInfluenceWindowChecks() {
        var models = mock(ModelIdentity.class);
        when(models.snapshot(any())).thenReturn(new ModelIdentity.Snapshot("", "chatgpt_plan/gpt-6.3-astra", true));
        var calibration = mock(TokenCalibration.class);
        String route = "chatgpt_plan/gpt-6.2-sol";
        when(calibration.forModel(eq(route), anyString())).thenReturn(ContextBreakdown.Calibration.COLD,
                new ContextBreakdown.Calibration(1000, 8, 8, 45, "v2/test"));
        var managed = new DefaultContextManager(history, mock(InstructionProvider.class), llm, json,
                80, 3, models, new ToolResultLimiter(json, 4096), true, calibration, null);
        managed.begin(new com.aiassistant.contracts.agent.AgentRequest(ctx, "question"));
        when(history.loadHistory(ctx, 0)).thenReturn(List.of(row(ctx.getTaskId(), 1, message("question ".repeat(500)))));
        var first = managed.prepare(new ContextRequest("chat", List.of(), 2000, 100), ctx).breakdown();
        int room = (int) Math.ceil(first.rawInput() * 1.12);
        assertThat(first.guardedInput()).isLessThan(room);
        // The corrected forecast alone fits, and the cold guard fits. Together they exceed this window.
        assertThatThrownBy(() -> managed.prepare(new ContextRequest("chat", List.of(), room + 100, 100), ctx))
                .isInstanceOfSatisfying(ContractException.class, e -> assertThat(e.getError().getCode())
                        .isEqualTo(ErrorCode.CONTEXT_OVERFLOW));
        verify(calibration, times(2)).forModel(eq(route), anyString());
        verifyNoInteractions(llm);
    }

    @Test
    void subscriptionTransportLimitStillAppliesToHighlyCompressibleInput() {
        var models = mock(ModelIdentity.class);
        when(models.snapshot(any())).thenReturn(new ModelIdentity.Snapshot("", "chatgpt_plan/gpt-6.3-astra", true));
        var managed = new DefaultContextManager(history, mock(InstructionProvider.class), llm, json, 80, 3, models);
        managed.begin(new com.aiassistant.contracts.agent.AgentRequest(ctx, "question"));
        when(history.loadHistory(ctx, 0)).thenReturn(List.of(row(ctx.getTaskId(), 1, message("word ".repeat(14000)))));
        var request = new ContextRequest("chat", List.of(), 32768, 1024);
        assertThat(manager.prepare(request, ctx).breakdown().guardedInput()).isLessThan(16000);
        assertThatThrownBy(() -> managed.prepare(request, ctx))
                .isInstanceOfSatisfying(ContractException.class, e -> assertThat(e.getError().getCode())
                        .isEqualTo(ErrorCode.CONTEXT_OVERFLOW));
        verifyNoInteractions(llm);
    }

    private StoredMessage row(UUID task, int seq, Message message) {
        return new StoredMessage(UUID.randomUUID(), ctx.getConversationId(), task, seq, seq - 1, message, Instant.now());
    }

    private static Message message(String text) { return new Message(Role.USER, text, List.of(), null); }
}
