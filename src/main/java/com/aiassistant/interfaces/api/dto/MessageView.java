package com.aiassistant.interfaces.api.dto;

import java.util.UUID;
import java.time.Instant;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.contracts.common.ErrorInfo;

public final class MessageView {
    private final UUID id;
    private final UUID taskId;
    private final long sequence;
    private final Role role;
    private final String content;
    private final Instant createdAt;
    @JsonCreator
    public MessageView(@JsonProperty("id") UUID id, @JsonProperty("taskId") UUID taskId, @JsonProperty("sequence") long sequence, @JsonProperty("role") Role role, @JsonProperty("content") String content, @JsonProperty("createdAt") Instant createdAt) {
        this.id = id;
        this.taskId = taskId;
        this.sequence = sequence;
        this.role = role;
        this.content = content;
        this.createdAt = createdAt;
    }
    public UUID getId() { return id; }
    public UUID getTaskId() { return taskId; }
    public long getSequence() { return sequence; }
    public Role getRole() { return role; }
    public String getContent() { return content; }
    public Instant getCreatedAt() { return createdAt; }
}
