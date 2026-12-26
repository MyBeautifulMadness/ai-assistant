package com.aiassistant.agent;

import com.aiassistant.budget.BudgetController;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.contracts.llm.ChatRequest.Purpose;
import com.aiassistant.contracts.llm.ToolCall;
import com.aiassistant.gateway.ModelInfoService;
import com.aiassistant.host.HostRecovery;
import com.aiassistant.host.HostSchedule;
import com.aiassistant.memory.JdbcMessageHistory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;

@Component
class TaskCheckpoints {
    record Progress(int nextIndex, int iterations, List<ToolCall> pending, String answer) {
        static final Progress NEW = new Progress(1, 0, List.of(), null);
    }

    private final JdbcTemplate db;
    private final JdbcMessageHistory history;
    private final HostSchedule schedule;
    private final HostRecovery recovery;
    private final BudgetController budget;
    private final ModelInfoService models;

    TaskCheckpoints(JdbcTemplate db, JdbcMessageHistory history, HostSchedule schedule, HostRecovery recovery,
            BudgetController budget, ModelInfoService models) {
        this.db = db;
        this.history = history;
        this.schedule = schedule;
        this.recovery = recovery;
        this.budget = budget;
        this.models = models;
    }

    // Only the append-only messages of this task are authoritative, even after compaction.
    Progress restore(ExecutionContext context) {
        var rows = history.taskHistory(context);
        if (rows.isEmpty()) return Progress.NEW;
        var pending = new ArrayDeque<ToolCall>();
        int iterations = 0;
        String answer = null;
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            var message = row.getMessage();
            if (row.getMessageIndex() != i || answer != null) throw invalid();
            if (i == 0) {
                if (message.getRole() != Role.USER) throw invalid();
                continue;
            }
            if (message.getRole() == Role.ASSISTANT && pending.isEmpty()) {
                iterations++;
                pending.addAll(message.getToolCalls());
                if (pending.isEmpty()) {
                    answer = message.getContent();
                    if (answer == null || answer.isBlank()) throw invalid();
                }
            } else if (message.getRole() == Role.TOOL && !pending.isEmpty()
                    && pending.removeFirst().getId().equals(message.getToolCallId())) {
                // Already committed. Never dispatch this tool again.
            } else throw invalid();
        }
        return new Progress(rows.size(), iterations, List.copyOf(pending), answer);
    }

    void beforeChat(Purpose purpose) {
        checkWindow();
        // Avoid re-running memory retrieval while waiting for the subscription.
        if (models.usesSubscription()) {
            var status = budget.preflight();
            BudgetController.checkBackgroundPause(status.getBackgroundPause());
            if (!status.allowsPlan(purpose)) throw pause();
        } else BudgetController.checkBackgroundPause(budget.backgroundPause());
    }

    void beforeTool(ExecutionContext context, int index) {
        checkWindow();
        BudgetController.checkBackgroundPause(budget.backgroundPause());
        int updated = db.update("""
                UPDATE tasks SET pending_tool_index=? WHERE id=? AND source='BACKGROUND' AND status='RUNNING'
                    AND deadline=? AND pending_tool_index IS NULL
                    AND NOT EXISTS (SELECT 1 FROM tasks WHERE source <> 'BACKGROUND' AND status='QUEUED')
                """, index, context.getTaskId(), Timestamp.from(context.getDeadline()));
        if (updated != 1) throw pause();
    }

    private void checkWindow() {
        Instant now = Instant.now();
        if (!schedule.currentOrNext(now).accepts(now) || !recovery.backgroundReady(now)) throw pause();
    }

    private static ContractException pause() {
        return new ContractException(new ErrorInfo(ErrorCode.RATE_LIMITED, "Фоновый шаг отложен.", true));
    }

    private static ContractException invalid() {
        return new ContractException(new ErrorInfo(ErrorCode.CONFLICT, "Неполная контрольная точка задачи.", false));
    }
}
