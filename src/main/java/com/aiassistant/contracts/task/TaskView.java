package com.aiassistant.contracts.task;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import com.aiassistant.contracts.common.ErrorInfo;

public final class TaskView {
    private final UUID id;
    private final UUID conversationId;
    private final Channel source;
    private final TaskStatus status;
    private final String answer;
    private final ErrorInfo error;
    private final Instant createdAt;
    private final Instant startedAt;
    private final Instant finishedAt;

    @JsonCreator
    public TaskView(@JsonProperty("id") UUID id,
            @JsonProperty("conversationId") UUID conversationId,
            @JsonProperty("source") Channel source,
            @JsonProperty("status") TaskStatus status,
            @JsonProperty("answer") String answer,
            @JsonProperty("error") ErrorInfo error,
            @JsonProperty("createdAt") Instant createdAt,
            @JsonProperty("startedAt") Instant startedAt,
            @JsonProperty("finishedAt") Instant finishedAt) {
        this.id = Objects.requireNonNull(id, "id");
        this.conversationId = Objects.requireNonNull(conversationId, "conversationId");
        this.source = Objects.requireNonNull(source, "source");
        this.status = Objects.requireNonNull(status, "status");
        this.answer = answer;
        this.error = error;
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt");
        this.startedAt = startedAt;
        this.finishedAt = finishedAt;
    }

    public UUID getId() {
        return id;
    }

    public UUID getConversationId() {
        return conversationId;
    }

    public Channel getSource() {
        return source;
    }

    public TaskStatus getStatus() {
        return status;
    }

    public String getAnswer() {
        return answer;
    }

    public ErrorInfo getError() {
        return error;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }
}
