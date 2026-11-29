package com.aiassistant.contracts.memory;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Objects;

public final class MemoryHit {
    private final MemoryEntry entry;
    private final double score;

    @JsonCreator
    public MemoryHit(@JsonProperty("entry") MemoryEntry entry,
            @JsonProperty("score") double score) {
        this.entry = Objects.requireNonNull(entry, "entry");
        this.score = score;
    }

    public MemoryEntry getEntry() {
        return entry;
    }

    public double getScore() {
        return score;
    }
}
