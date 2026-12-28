package com.aiassistant.contracts.task;

import java.util.Optional;
import java.time.Duration;
import java.util.UUID;
import com.aiassistant.contracts.agent.AgentResult;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.common.Page;
import com.aiassistant.contracts.common.PageRequest;

public interface TaskService {
    TaskView submit(UUID ownerId, SubmitTaskRequest request);
    TaskView submitProjectReview(UUID ownerId, UUID projectId, Channel channel, int issue);
    TaskView submitBackground(UUID ownerId, UUID conversationId, String text, String key, Duration estimatedDuration);
    TaskView get(UUID ownerId, UUID taskId);
    Page<TaskView> list(UUID ownerId, UUID conversationId, PageRequest page);
    Optional<ClaimedTask> claimNext();
    void succeed(UUID taskId, AgentResult result);
    void fail(UUID taskId, ErrorInfo error);
    boolean deferBackground(UUID taskId, ErrorInfo error);
    int recoverInterrupted();
}
