package com.aiassistant.contracts.memory;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import com.aiassistant.contracts.llm.Message;

public final class StoredMessage {
    private final UUID id;
    private final UUID conversationId;
    private final UUID taskId;
    private final long sequence;
    private final int messageIndex;
    private final Message message;
    private final Instant createdAt;

    @JsonCreator
    public StoredMessage(@JsonProperty("id") UUID id,
            @JsonProperty("conversationId") UUID conversationId,
            @JsonProperty("taskId") UUID taskId,
            @JsonProperty("sequence") long sequence,
            @JsonProperty("messageIndex") int messageIndex,
            @JsonProperty("message") Message message,
            @JsonProperty("createdAt") Instant createdAt) {
        this.id = Objects.requireNonNull(id, "id");
        this.conversationId = Objects.requireNonNull(conversationId, "conversationId");
        this.taskId = Objects.requireNonNull(taskId, "taskId");
        this.sequence = sequence;
        this.messageIndex = messageIndex;
        this.message = Objects.requireNonNull(message, "message");
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt");
    }

    public UUID getId() {
        return id;
    }

    public UUID getConversationId() {
        return conversationId;
    }

    public UUID getTaskId() {
        return taskId;
    }

    public long getSequence() {
        return sequence;
    }

    public int getMessageIndex() {
        return messageIndex;
    }

    public Message getMessage() {
        return message;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
