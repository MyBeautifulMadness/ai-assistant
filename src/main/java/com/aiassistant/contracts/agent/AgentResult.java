package com.aiassistant.contracts.agent;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Objects;

public final class AgentResult {
    private final String answer;
    private final int iterations;

    @JsonCreator
    public AgentResult(@JsonProperty("answer") String answer,
            @JsonProperty("iterations") int iterations) {
        this.answer = Objects.requireNonNull(answer, "answer");
        this.iterations = iterations;
    }

    public String getAnswer() {
        return answer;
    }

    public int getIterations() {
        return iterations;
    }
}
