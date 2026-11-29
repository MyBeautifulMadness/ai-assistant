package com.aiassistant.contracts.llm;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

public final class TokenUsage {
    private final long inputTokens;
    private final long outputTokens;

    @JsonCreator
    public TokenUsage(@JsonProperty("inputTokens") long inputTokens,
            @JsonProperty("outputTokens") long outputTokens) {
        this.inputTokens = inputTokens;
        this.outputTokens = outputTokens;
        if (inputTokens < 0 || outputTokens < 0) throw new IllegalArgumentException("Negative token usage");
    }

    public long getInputTokens() {
        return inputTokens;
    }

    public long getOutputTokens() {
        return outputTokens;
    }
}
