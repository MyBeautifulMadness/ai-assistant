package com.aiassistant.contracts.common;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Objects;

public final class Page<T> {
    private final List<T> items;
    private final int offset;
    private final boolean hasMore;

    @JsonCreator
    public Page(@JsonProperty("items") List<T> items,
            @JsonProperty("offset") int offset,
            @JsonProperty("hasMore") boolean hasMore) {
        this.items = List.copyOf(Objects.requireNonNull(items, "items"));
        this.offset = offset;
        this.hasMore = hasMore;
    }

    public List<T> getItems() {
        return items;
    }

    public int getOffset() {
        return offset;
    }

    public boolean isHasMore() {
        return hasMore;
    }
}
