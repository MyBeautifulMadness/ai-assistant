package com.aiassistant.interfaces.api.dto;

import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.task.Channel;
import com.aiassistant.contracts.task.TaskStatus;
import com.aiassistant.contracts.task.TaskView;

import java.time.Instant;
import java.util.UUID;

public record TaskResponse(UUID id, long conversationNumber, Channel source, TaskStatus status,
        String answer, ErrorInfo error, Instant createdAt, Instant startedAt, Instant finishedAt) {
    public static TaskResponse of(TaskView task, long number) {
        return new TaskResponse(task.getId(), number, task.getSource(), task.getStatus(), task.getAnswer(),
            task.getError(), task.getCreatedAt(), task.getStartedAt(), task.getFinishedAt());
    }
}
