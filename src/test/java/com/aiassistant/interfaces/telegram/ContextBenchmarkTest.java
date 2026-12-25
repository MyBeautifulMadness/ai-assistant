package com.aiassistant.interfaces.telegram;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ContextBenchmarkTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void answersDependOnTheActualToolOutputAndQuestion() throws IOException {
        var request = withLog("BATTLE=26\nMORALE_SHIFT turn=3 delta=+7\nWINNER=RED");
        assertThat(ContextBenchmark.decide(request).answer()).isEqualTo("Бой 26, ход 3, мораль +7, победитель RED");
        request.withArray("messages").addObject().put("role", "user").put("content", "А если до события было 50?");
        assertThat(ContextBenchmark.decide(request).answer()).isEqualTo("Мораль после события 57");
    }

    @Test
    void cannotGuessTheEventFromASavedAnswerOrThePrompt() {
        var request = withLog("BATTLE=4821\nWINNER=BLUE");
        request.withArray("messages").addObject().put("role", "assistant").put("content", "MORALE_SHIFT turn=87 delta=-17");
        request.withArray("messages").addObject().put("role", "user").put("content", ContextBenchmark.QUESTIONS.getLast());
        assertThatThrownBy(() -> ContextBenchmark.decide(request))
                .isInstanceOf(IOException.class).hasMessage("Missing morale event");
    }

    private ObjectNode withLog(String text) {
        var request = json.createObjectNode();
        var output = json.createObjectNode().put("status", "SUCCESS");
        output.putObject("data").put("content", text);
        request.putArray("messages").addObject().put("role", "tool").put("content", output.toString());
        return request;
    }
}
