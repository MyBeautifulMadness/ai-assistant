package com.aiassistant.tasks;

import com.aiassistant.budget.BudgetController;
import com.aiassistant.agent.TaskClassifier;
import com.aiassistant.budget.OwnerActivity;
import com.aiassistant.host.HostRecovery;
import com.aiassistant.host.HostSchedule;
import com.aiassistant.project.ProjectWindow;
import com.aiassistant.contracts.agent.AgentRequest;
import com.aiassistant.contracts.agent.AgentResult;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.common.Page;
import com.aiassistant.contracts.common.PageRequest;
import com.aiassistant.contracts.memory.ConversationService;
import com.aiassistant.contracts.task.Channel;
import com.aiassistant.contracts.task.ClaimedTask;
import com.aiassistant.contracts.task.SubmitTaskRequest;
import com.aiassistant.contracts.task.TaskService;
import com.aiassistant.contracts.task.TaskStatus;
import com.aiassistant.contracts.task.TaskView;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

@Service
class JdbcTaskService implements TaskService {
    private static final long CLAIM_LOCK = 1409694610L;
    private final JdbcTemplate db;
    private final ConversationService conversations;
    private final OwnerActivity activity;
    private final BudgetController budget;
    private final ObjectMapper json;
    private final long deadlineMillis;
    private final HostSchedule schedule;
    private final HostRecovery recovery;
    private final ProjectWindow project;

    JdbcTaskService(JdbcTemplate db, ConversationService conversations, ObjectMapper json, OwnerActivity activity,
            BudgetController budget,
            @Value("${assistant.task.deadline:5m}") Duration deadline, HostSchedule schedule, HostRecovery recovery,
            ProjectWindow project) {
        this.project = project;
        this.schedule = schedule;
        this.recovery = recovery;
        this.db = db;
        this.conversations = conversations;
        this.activity = activity;
        this.budget = budget;
        this.json = json;
        deadlineMillis = deadline.toMillis();
        if (deadlineMillis <= 0) {
            throw new IllegalArgumentException("Task deadline must be positive");
        }
    }

    @Override
    @Transactional
    public TaskView submit(UUID ownerId, SubmitTaskRequest request) {
        return insert(ownerId, request, null, false);
    }

    // The caller must link this task to the exact draft in the same transaction.
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public TaskView submitProjectReview(UUID ownerId, UUID projectId, Channel channel, int issue) {
        if (channel != Channel.CLI && channel != Channel.TELEGRAM) throw new IllegalArgumentException("Owner only");
        UUID chat = db.queryForObject("SELECT id FROM conversations WHERE project_id=? AND owner_id=?",
                UUID.class, projectId, ownerId);
        return insert(ownerId, new SubmitTaskRequest(chat, "Повторно проверь план Issue №" + issue, channel,
                "project-review:" + UUID.randomUUID()), null, true);
    }

    @Override
    @Transactional
    public TaskView submitBackground(UUID ownerId, UUID conversationId, String text, String key, Duration estimate) {
        if (estimate == null || estimate.isNegative() || estimate.isZero() || !schedule.fitsFullWindow(estimate)
                || estimate.compareTo(Duration.ofDays(1)) > 0 || estimate.toMillis() < 1) {
            throw error(ErrorCode.INVALID_ARGUMENT, "Разделите работу на шаги, которые помещаются в период работы ПК.");
        }
        return insert(ownerId, new SubmitTaskRequest(conversationId, text, Channel.BACKGROUND, key), estimate.toMillis(), true);
    }

    private TaskView insert(UUID ownerId, SubmitTaskRequest request, Long estimate, boolean allowProject) {
        String key = request.getIdempotencyKey();
        if (key.length() > 128 || key.indexOf(0) >= 0 || request.getText().indexOf(0) >= 0) {
            throw error(ErrorCode.INVALID_ARGUMENT, "Invalid task text or idempotency key");
        }
        UUID conversationId = request.getConversationId();
        if (db.queryForList("""
                SELECT id FROM conversations WHERE owner_id = ? AND id = ? AND deleted_at IS NULL
                    AND (project_id IS NULL OR ?) FOR KEY SHARE
                """, UUID.class, ownerId, conversationId, allowProject).isEmpty()) {
            throw error(ErrorCode.NOT_FOUND, "Диалог не найден.");
        }
        var inserted = db.query("""
            INSERT INTO tasks (id, owner_id, conversation_id, workspace_id, source, idempotency_key, text, trace_id,
                               estimate_ms, background_purpose)
            SELECT ?, owner_id, id, workspace_id, ?, ?, ?, ?, ?, ?
            FROM conversations WHERE owner_id = ? AND id = ?
            ON CONFLICT (owner_id, source, idempotency_key) DO NOTHING
            RETURNING *
            """, this::view, UUID.randomUUID(), request.getSource().name(), key, request.getText(),
            UUID.randomUUID().toString().replace("-", ""), estimate,
            request.getSource() == Channel.BACKGROUND ? TaskClassifier.classify(request.getText()).name() : null,
            ownerId, conversationId);
        if (!inserted.isEmpty()) {
            if (request.getSource() != Channel.BACKGROUND) activity.recordRequest(inserted.getFirst().getCreatedAt());
            return inserted.getFirst();
        }
        return db.query("""
            SELECT * FROM tasks WHERE owner_id = ? AND source = ? AND idempotency_key = ?
            """, (rs, row) -> {
                if (!conversationId.equals(rs.getObject("conversation_id", UUID.class))
                        || !request.getText().equals(rs.getString("text"))
                        || !java.util.Objects.equals(estimate, rs.getObject("estimate_ms", Long.class))) {
                    throw error(ErrorCode.CONFLICT, "Idempotency key already belongs to a different request");
                }
                return view(rs, row);
            }, ownerId, request.getSource().name(), key).stream().findFirst()
            .orElseThrow(() -> error(ErrorCode.NOT_FOUND, "Conversation not found"));
    }

    @Override
    public TaskView get(UUID ownerId, UUID taskId) {
        return db.query("""
            SELECT t.* FROM tasks t JOIN conversations c ON c.id = t.conversation_id
            WHERE t.owner_id = ? AND t.id = ? AND c.deleted_at IS NULL AND c.project_id IS NULL
            """, this::view, ownerId, taskId)
            .stream().findFirst().orElseThrow(() -> error(ErrorCode.NOT_FOUND, "Task not found"));
    }

    @Override
    public Page<TaskView> list(UUID ownerId, UUID conversationId, PageRequest page) {
        conversations.get(ownerId, conversationId);
        var rows = db.query("""
            SELECT * FROM tasks WHERE owner_id = ? AND conversation_id = ?
            ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?
            """, this::view, ownerId, conversationId, page.getLimit() + 1, page.getOffset());
        int size = Math.min(rows.size(), page.getLimit());
        return new Page<>(rows.subList(0, size), page.getOffset(), rows.size() > size);
    }

    @Override
    @Transactional
    public Optional<ClaimedTask> claimNext() {
        if (!Boolean.TRUE.equals(db.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean.class, CLAIM_LOCK))) {
            return Optional.empty();
        }
        Instant now = Instant.now();
        boolean allowBackground = schedule.fits(now, Duration.ofMillis(deadlineMillis)) && recovery.backgroundReady(now);
        return db.query("""
            WITH next_task AS (
                SELECT t.id FROM tasks t
                WHERE t.status = 'QUEUED' AND NOT EXISTS (SELECT 1 FROM tasks WHERE status = 'RUNNING')
                  AND (t.source <> 'BACKGROUND' OR (? AND coalesce(t.estimate_ms, 0) <= ?
                    AND (t.resume_at IS NULL OR t.resume_at <= statement_timestamp())
                    AND NOT EXISTS (
                        SELECT 1 FROM project_idea_runs r WHERE r.task_id=t.id AND NOT EXISTS (
                            SELECT 1 FROM project_idea_dispatchable q WHERE q.task_id=t.id AND q.owner_id=t.owner_id
                            AND ? AND q.owner_id=? AND lower(q.repository)=lower(?) AND q.last_success_at>=?
                            AND NOT EXISTS (SELECT 1 FROM project_dispatchable d WHERE d.project_id=q.project_id
                                AND d.status='QUEUED')))
                    AND NOT EXISTS (
                        SELECT 1 FROM project_task_links l WHERE l.task_id=t.id AND NOT EXISTS (
                            SELECT 1 FROM project_dispatchable q WHERE q.task_id=t.id AND q.owner_id=t.owner_id
                            AND (q.stage<>'DEVELOPMENT' OR ?)
                            AND ((q.stage<>'REVIEW' AND q.code_round=0) OR ?)
                            AND q.owner_id=? AND lower(q.repository)=lower(?) AND q.last_success_at>=?))
                    AND NOT EXISTS (SELECT 1 FROM tasks other WHERE other.conversation_id = t.conversation_id
                        AND other.source = 'BACKGROUND' AND other.status = 'QUEUED'
                        AND NOT EXISTS (SELECT 1 FROM project_task_links l WHERE l.task_id=other.id)
                        AND NOT EXISTS (SELECT 1 FROM project_idea_runs r WHERE r.task_id=other.id)
                        AND (other.created_at, other.id) < (t.created_at, t.id))))
                ORDER BY (t.source = 'BACKGROUND'), t.created_at, t.id LIMIT 1 FOR UPDATE OF t SKIP LOCKED
            )
            UPDATE tasks SET status = 'RUNNING', started_at = statement_timestamp(), resume_at = NULL, pause_reason = NULL,
                deadline = statement_timestamp() + (? * INTERVAL '1 millisecond')
            FROM next_task WHERE tasks.id = next_task.id RETURNING tasks.*
            """, (rs, row) -> {
                var context = new ExecutionContext(rs.getObject("owner_id", UUID.class),
                    rs.getObject("conversation_id", UUID.class), rs.getObject("id", UUID.class),
                    rs.getString("trace_id"), rs.getObject("workspace_id", UUID.class), rs.getString("cwd"),
                    instant(rs, "deadline"));
                var channel = Channel.valueOf(rs.getString("source"));
                return new ClaimedTask(new AgentRequest(channel == Channel.BACKGROUND ? context.asBackground() : context,
                        rs.getString("text")), channel);
            }, allowBackground, schedule.remainingMillis(now), project.ideasEnabled(), project.owner(), project.repository(),
                    project.freshSince(now), project.developmentEnabled(), project.codeReviewEnabled(), project.owner(), project.repository(),
                    project.freshSince(now), deadlineMillis).stream().findFirst();
    }

    @Override
    public void succeed(UUID taskId, AgentResult result) {
        if (result.getIterations() <= 0) {
            throw error(ErrorCode.INVALID_ARGUMENT, "Agent result must contain a positive iteration count");
        }
        requireRunning(db.update("""
            UPDATE tasks SET status = 'SUCCEEDED', answer = ?, iterations = ?,
                finished_at = GREATEST(started_at, statement_timestamp()) WHERE id = ? AND status = 'RUNNING'
            """, result.getAnswer(), result.getIterations(), taskId));
    }

    @Override
    public void fail(UUID taskId, ErrorInfo error) {
        requireRunning(db.update("""
            UPDATE tasks SET status = 'FAILED', error = CAST(? AS jsonb),
                finished_at = GREATEST(started_at, statement_timestamp()) WHERE id = ? AND status = 'RUNNING'
            """, encode(error), taskId));
    }

    @Override
    public boolean deferBackground(UUID taskId, ErrorInfo error) {
        long seconds = switch (error.getCode()) {
            case RATE_LIMITED, INTERRUPTED, DEADLINE_EXCEEDED -> 30;
            case BUDGET_EXCEEDED -> 300;
            case LLM_UNAVAILABLE -> 60;
            default -> 0;
        };
        if (seconds == 0) return false;
        // Re-read the ledger after the failed attempt. Never park a task overnight for a live hold.
        var pause = error.getCode() == ErrorCode.BUDGET_EXCEEDED ? budget.backgroundPause() : null;
        Instant retryAt = pause != null && pause.recheckAt() != null
                ? pause.recheckAt() : Instant.now().plusSeconds(seconds);
        if (error.getCode() == ErrorCode.RATE_LIMITED) retryAt = budget.nextBudgetCheck(retryAt);
        Instant retry = schedule.nextStart(retryAt);
        String reason = pause == null ? error.getCode().name() : pause.reason().name();
        return db.update("""
                UPDATE tasks SET status='QUEUED', started_at=NULL, deadline=NULL, resume_at=?,
                    prior_run_ms=prior_run_ms + greatest(0, extract(epoch FROM statement_timestamp()-started_at)*1000)::bigint,
                    pause_reason=?, pause_count=pause_count+1
                WHERE id=? AND source='BACKGROUND' AND status='RUNNING' AND pending_tool_index IS NULL
                    AND NOT EXISTS (SELECT 1 FROM llm_budget_calls b WHERE b.task_id=tasks.id
                        AND (b.state IN ('HELD','UNKNOWN') OR (b.state='SETTLED' AND EXISTS (
                            SELECT 1 FROM project_task_links l WHERE l.task_id=tasks.id
                            UNION ALL SELECT 1 FROM project_idea_runs r WHERE r.task_id=tasks.id))))
                """, java.sql.Timestamp.from(retry), reason, taskId) == 1;
    }

    @Override
    @Transactional
    public int recoverInterrupted() {
        db.update("""
            UPDATE tasks SET status='QUEUED', started_at=NULL, deadline=NULL,
                resume_at=statement_timestamp(), pause_reason='RESTART', pause_count=pause_count+1
            WHERE source='BACKGROUND' AND status='RUNNING' AND pending_tool_index IS NULL
                AND NOT EXISTS (SELECT 1 FROM llm_budget_calls b WHERE b.task_id=tasks.id
                    AND (b.state IN ('HELD','UNKNOWN') OR (b.state='SETTLED' AND EXISTS (
                        SELECT 1 FROM project_task_links l WHERE l.task_id=tasks.id
                        UNION ALL SELECT 1 FROM project_idea_runs r WHERE r.task_id=tasks.id))))
            """);
        var error = new ErrorInfo(ErrorCode.INTERRUPTED, "Worker restarted; external effects may be unknown", false);
        return db.update("""
            UPDATE tasks SET status = 'FAILED', error = CAST(? AS jsonb),
                finished_at = GREATEST(started_at, statement_timestamp()) WHERE status = 'RUNNING'
            """, encode(error));
    }

    private TaskView view(ResultSet rs, int row) throws SQLException {
        String stored = rs.getString("error");
        try {
            return new TaskView(rs.getObject("id", UUID.class), rs.getObject("conversation_id", UUID.class),
                Channel.valueOf(rs.getString("source")), TaskStatus.valueOf(rs.getString("status")),
                rs.getString("answer"), stored == null ? null : json.readValue(stored, ErrorInfo.class),
                instant(rs, "created_at"), instant(rs, "started_at"), instant(rs, "finished_at"));
        } catch (JsonProcessingException e) {
            throw new SQLException("Invalid stored task error", e);
        }
    }

    private String encode(ErrorInfo error) {
        try {
            return json.writeValueAsString(error);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to serialize task error", e);
        }
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var timestamp = rs.getObject(column, OffsetDateTime.class);
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static void requireRunning(int updated) {
        if (updated != 1) {
            throw error(ErrorCode.CONFLICT, "Task is not running");
        }
    }

    private static ContractException error(ErrorCode code, String message) {
        return new ContractException(new ErrorInfo(code, message, false));
    }
}
