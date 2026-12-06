package com.aiassistant.context;

import com.aiassistant.contracts.common.*;
import com.aiassistant.contracts.llm.*;
import com.aiassistant.contracts.memory.*;
import com.aiassistant.contracts.system.InstructionProvider;
import com.aiassistant.contracts.tool.ToolDefinition;
import com.aiassistant.memory.JdbcMessageHistory;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DefaultContextManagerTest {
    private final JdbcMessageHistory history = mock(JdbcMessageHistory.class);
    private final LlmClient llm = mock(LlmClient.class);
    private final ObjectMapper json = new ObjectMapper();
    private final DefaultContextManager manager = new DefaultContextManager(history, mock(InstructionProvider.class),
        llm, json, 80, 3);
    private final UUID old = UUID.randomUUID();
    private final ExecutionContext ctx = new ExecutionContext(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
        "1".repeat(32), UUID.randomUUID(), ".", Instant.now().plusSeconds(60));

    @Test
    void summarizesWholeGroupsThroughGatewayAndRetainsRecentMessages() {
        var call = new Message(Role.ASSISTANT, null, List.of(new ToolCall("id", "read", "{}")), null);
        var result = new Message(Role.TOOL, "данные".repeat(60), List.of(), "id");
        var recent = message("recent");
        var current = message("current");
        when(history.loadHistory(ctx, 0)).thenReturn(List.of(row(old, 1, call), row(old, 2, result),
            row(old, 3, recent), row(ctx.getTaskId(), 4, current)));
        when(llm.chat(any(), eq(ctx))).thenReturn(new ChatResponse(new Message(Role.ASSISTANT, "short", List.of(), null),
            FinishReason.STOP, null, "test"));
        var request = new ContextRequest("test", List.of(), 1750, 100);
        var prepared = manager.prepare(request, ctx);
        assertThat(prepared.isCompacted()).isTrue();
        assertThat(prepared.getMessages()).endsWith(recent, current).doesNotContain(call, result);
        assertThat(prepared.getEstimatedInputTokens() + 100).isLessThanOrEqualTo(1750);
        var prompt = ArgumentCaptor.forClass(ChatRequest.class);
        verify(llm).chat(prompt.capture(), eq(ctx));
        assertThat(prompt.getValue().getTools()).isEmpty();
        assertThat(prompt.getValue().getMessages().getLast().getContent()).contains("toolCallId", "данные", "read");
        verify(history).saveSummary(argThat(s -> s.getThroughSequence() == 2 && s.getText().equals("short")), eq(ctx));
    }

    @Test
    void keepsActiveToolGroupEvenWhenItsResultAloneExhaustsTheBudget() {
        var call = new Message(Role.ASSISTANT, null, List.of(new ToolCall("id", "read", "{}")), null);
        var result = new Message(Role.TOOL, "x".repeat(3000), List.of(), "id");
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
        var tool = new ToolDefinition("read", "description".repeat(200), json.createObjectNode());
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

    private StoredMessage row(UUID task, int seq, Message message) {
        return new StoredMessage(UUID.randomUUID(), ctx.getConversationId(), task, seq, seq - 1, message, Instant.now());
    }

    private static Message message(String text) { return new Message(Role.USER, text, List.of(), null); }
}
