package com.aiassistant.contracts.memory;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Objects;

public final class MemoryQuery {
    private final String text;
    private final int limit;
    private final MemoryScope scope;

    @JsonCreator
    public MemoryQuery(@JsonProperty("text") String text,
            @JsonProperty("limit") int limit,
            @JsonProperty("scope") MemoryScope scope) {
        this.text = Objects.requireNonNull(text, "text");
        this.limit = limit;
        this.scope = Objects.requireNonNull(scope, "scope");
        if (limit < 1 || limit > 20) throw new IllegalArgumentException("Invalid memory limit");
    }

    public String getText() {
        return text;
    }

    public int getLimit() {
        return limit;
    }

    public MemoryScope getScope() {
        return scope;
    }
}
