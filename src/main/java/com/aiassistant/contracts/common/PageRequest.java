package com.aiassistant.contracts.common;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

public final class PageRequest {
    private final int offset;
    private final int limit;

    @JsonCreator
    public PageRequest(@JsonProperty("offset") int offset,
            @JsonProperty("limit") int limit) {
        this.offset = offset;
        this.limit = limit;
        if (offset < 0 || limit < 1 || limit > 100) throw new IllegalArgumentException("Invalid page");
    }

    public int getOffset() {
        return offset;
    }

    public int getLimit() {
        return limit;
    }
}
