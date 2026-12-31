package com.aiassistant.contracts.common;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public final class ExecutionContext {
    public enum Workload { OWNER, BACKGROUND }

    private final Workload workload;
    private final UUID ownerId;
    private final UUID conversationId;
    private final UUID taskId;
    private final String traceId;
    private final UUID workspaceId;
    private final String cwd;
    private final Instant deadline;

    @JsonCreator
    public ExecutionContext(@JsonProperty("ownerId") UUID ownerId,
            @JsonProperty("conversationId") UUID conversationId,
            @JsonProperty("taskId") UUID taskId,
            @JsonProperty("traceId") String traceId,
            @JsonProperty("workspaceId") UUID workspaceId,
            @JsonProperty("cwd") String cwd,
            @JsonProperty("deadline") Instant deadline) {
        this(ownerId, conversationId, taskId, traceId, workspaceId, cwd, deadline, Workload.OWNER);
    }

    private ExecutionContext(UUID ownerId, UUID conversationId, UUID taskId, String traceId,
            UUID workspaceId, String cwd, Instant deadline, Workload workload) {
        this.workload = workload;
        this.ownerId = Objects.requireNonNull(ownerId, "ownerId");
        this.conversationId = Objects.requireNonNull(conversationId, "conversationId");
        this.taskId = Objects.requireNonNull(taskId, "taskId");
        this.traceId = Objects.requireNonNull(traceId, "traceId");
        this.workspaceId = Objects.requireNonNull(workspaceId, "workspaceId");
        this.cwd = Objects.requireNonNull(cwd, "cwd");
        this.deadline = Objects.requireNonNull(deadline, "deadline");
        if (!traceId.matches("[0-9a-f]{32}") || traceId.equals("0".repeat(32))) throw new IllegalArgumentException("Invalid traceId");
    }

    public UUID getOwnerId() {
        return ownerId;
    }

    public UUID getConversationId() {
        return conversationId;
    }

    public UUID getTaskId() {
        return taskId;
    }

    public String getTraceId() {
        return traceId;
    }

    public UUID getWorkspaceId() {
        return workspaceId;
    }

    public String getCwd() {
        return cwd;
    }

    public Instant getDeadline() {
        return deadline;
    }

    public ExecutionContext reserveTime(java.time.Duration remaining) {
        if (remaining.isNegative()) throw new IllegalArgumentException("Invalid time reserve");
        return new ExecutionContext(ownerId, conversationId, taskId, traceId, workspaceId, cwd,
                deadline.minus(remaining), workload);
    }

    // Only the internal scheduler can mark work as background. Keep the wire contract unchanged.
    public ExecutionContext asBackground() {
        return new ExecutionContext(ownerId, conversationId, taskId, traceId, workspaceId, cwd, deadline,
                Workload.BACKGROUND);
    }

    public Workload workload() {
        return workload;
    }
}
