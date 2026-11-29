package com.aiassistant.contracts.memory;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.Objects;

public final class ContextSummary {
    private final String text;
    private final long throughSequence;
    private final Instant createdAt;

    @JsonCreator
    public ContextSummary(@JsonProperty("text") String text,
            @JsonProperty("throughSequence") long throughSequence,
            @JsonProperty("createdAt") Instant createdAt) {
        this.text = Objects.requireNonNull(text, "text");
        this.throughSequence = throughSequence;
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt");
    }

    public String getText() {
        return text;
    }

    public long getThroughSequence() {
        return throughSequence;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
