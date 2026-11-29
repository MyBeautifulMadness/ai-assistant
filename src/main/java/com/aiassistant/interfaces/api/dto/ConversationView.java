package com.aiassistant.interfaces.api.dto;

import java.util.UUID;
import java.time.Instant;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.contracts.common.ErrorInfo;

public final class ConversationView {
    private final UUID id;
    private final String title;
    private final Instant createdAt;
    @JsonCreator
    public ConversationView(@JsonProperty("id") UUID id, @JsonProperty("title") String title, @JsonProperty("createdAt") Instant createdAt) {
        this.id = id;
        this.title = title;
        this.createdAt = createdAt;
    }
    public UUID getId() { return id; }
    public String getTitle() { return title; }
    public Instant getCreatedAt() { return createdAt; }
}
