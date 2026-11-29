package com.aiassistant.support;

import com.aiassistant.contracts.agent.*;
import com.aiassistant.contracts.common.*;
import com.aiassistant.contracts.llm.*;
import com.aiassistant.contracts.memory.*;
import com.aiassistant.contracts.system.*;
import com.aiassistant.contracts.reminder.*;
import com.aiassistant.contracts.tool.*;
import java.util.*;
import static org.mockito.Mockito.*;

/** Test-only factories: no production bean registration or external calls. */
public final class ContractFakes {
    private ContractFakes() {}
    public static Agent agent(String answer) {
        return request -> new AgentResult(answer, 1);
    }
    public static LlmClient llm(ChatResponse... responses) {
        Deque<ChatResponse> script = new ArrayDeque<>(List.of(responses));
        LlmClient mock = mock(LlmClient.class);
        when(mock.chat(any(), any())).thenAnswer(call -> {
            if (script.isEmpty()) throw new AssertionError("Unexpected LLM call");
            return script.removeFirst();
        });
        when(mock.embed(any(), any())).thenThrow(new AssertionError("Script embeddings in the test"));
        return mock;
    }
    public static ContextManager context(List<Message> messages) {
        ContextManager mock = mock(ContextManager.class);
        when(mock.prepare(any(), any())).thenAnswer(call -> new PreparedContext(messages, 100, false));
        return mock;
    }
    public static InstructionProvider instructions() {
        InstructionProvider mock = mock(InstructionProvider.class);
        when(mock.resolveAgents(any())).thenReturn(List.of());
        when(mock.listSkills(any())).thenReturn(List.of());
        when(mock.loadSkill(anyString(), any())).thenThrow(new AssertionError("Script skill in the test"));
        return mock;
    }
    public static SandboxExecutor sandbox() {
        return (request, context) -> { throw new ContractException(new ErrorInfo(ErrorCode.SANDBOX_UNAVAILABLE, "Test sandbox not configured", false)); };
    }
    public static ConversationService conversations() { return mock(ConversationService.class); }
    public static DeliveryPort delivery() { return mock(DeliveryPort.class); }
}
