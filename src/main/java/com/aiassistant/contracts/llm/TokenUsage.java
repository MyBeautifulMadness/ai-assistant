package com.aiassistant.contracts.llm;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

public final class TokenUsage {
    private final long inputTokens;
    private final long outputTokens;
    private final long cachedTokens;
    private final long cacheWriteTokens;

    public TokenUsage(long inputTokens, long outputTokens) {
        this(inputTokens, outputTokens, 0, 0);
    }

    @JsonCreator
    public TokenUsage(@JsonProperty("inputTokens") long inputTokens,
            @JsonProperty("outputTokens") long outputTokens,
            @JsonProperty("cachedTokens") long cachedTokens,
            @JsonProperty("cacheWriteTokens") long cacheWriteTokens) {
        this.inputTokens = inputTokens;
        this.outputTokens = outputTokens;
        this.cachedTokens = cachedTokens;
        this.cacheWriteTokens = cacheWriteTokens;
        if (inputTokens < 0 || outputTokens < 0) throw new IllegalArgumentException("Negative token usage");
        if (cachedTokens < 0 || cacheWriteTokens < 0 || cacheWriteTokens > inputTokens - cachedTokens) {
            throw new IllegalArgumentException("Invalid input token breakdown");
        }
    }

    public long getInputTokens() {
        return inputTokens;
    }

    public long getOutputTokens() {
        return outputTokens;
    }

    public long getCachedTokens() {
        return cachedTokens;
    }

    public long getCacheWriteTokens() {
        return cacheWriteTokens;
    }
}
