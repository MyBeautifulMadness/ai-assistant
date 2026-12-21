package com.aiassistant.contracts.memory;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public final class MemoryEntry {
    private final UUID id;
    private final UUID ownerId;
    private final UUID sourceConversationId;
    private final UUID sourceTaskId;
    private final String text;
    private final String key;
    private final Instant createdAt;

    public MemoryEntry(UUID id, UUID ownerId, UUID sourceConversationId, UUID sourceTaskId, String text, Instant createdAt) {
        this(id, ownerId, sourceConversationId, sourceTaskId, text, createdAt, null);
    }

    @JsonCreator
    public MemoryEntry(@JsonProperty("id") UUID id,
            @JsonProperty("ownerId") UUID ownerId,
            @JsonProperty("sourceConversationId") UUID sourceConversationId,
            @JsonProperty("sourceTaskId") UUID sourceTaskId,
            @JsonProperty("text") String text,
            @JsonProperty("createdAt") Instant createdAt, @JsonProperty("key") String key) {
        this.id = Objects.requireNonNull(id, "id");
        this.ownerId = Objects.requireNonNull(ownerId, "ownerId");
        this.sourceConversationId = Objects.requireNonNull(sourceConversationId, "sourceConversationId");
        this.sourceTaskId = Objects.requireNonNull(sourceTaskId, "sourceTaskId");
        this.text = Objects.requireNonNull(text, "text");
        this.key = key;
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt");
    }

    public UUID getId() {
        return id;
    }

    public UUID getOwnerId() {
        return ownerId;
    }

    public UUID getSourceConversationId() {
        return sourceConversationId;
    }

    public UUID getSourceTaskId() {
        return sourceTaskId;
    }

    public String getText() {
        return text;
    }

    public String getKey() {
        return key;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
