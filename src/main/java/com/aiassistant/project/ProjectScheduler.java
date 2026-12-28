package com.aiassistant.project;

import com.aiassistant.budget.PlanRouting;
import com.aiassistant.contracts.llm.ChatRequest.Purpose;
import com.aiassistant.config.OwnerIdentity;
import com.aiassistant.contracts.task.TaskService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Enqueue at most one eligible step. The regular task worker owns execution, recovery and priority. */
@Component
class ProjectScheduler {
    private static final Logger LOG = LoggerFactory.getLogger(ProjectScheduler.class);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ProjectWindow window;
    private final OwnerIdentity owner;
    private final TaskService tasks;
    private final ProjectAdmission admission;
    private final boolean worker;
    private final java.util.concurrent.ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("project-scheduler").factory());

    ProjectScheduler(JdbcTemplate db, PlatformTransactionManager transactions, ProjectWindow window,
            OwnerIdentity owner, TaskService tasks, ProjectAdmission admission,
            @Value("${assistant.task.worker.enabled:false}") boolean worker) {
        this.db = db;
        this.tx = new TransactionTemplate(transactions);
        this.window = window;
        this.owner = owner;
        this.tasks = tasks;
        this.admission = admission;
        this.worker = worker;
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (!worker || !window.enabled()) return;
        timer.scheduleWithFixedDelay(() -> {
            try {
                tick();
            } catch (RuntimeException e) {
                LOG.warn("Project scheduler will retry ({})", e.getClass().getSimpleName());
            }
        }, 5, 30, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() { timer.shutdownNow(); }

    record Step(UUID project, int number, int revision, long version, int round, String stage,
                UUID reviewOf, UUID revisionOf, int rework, Purpose purpose) {
        String action() {
            return switch (stage) {
                case "PLAN_REVIEW" -> "Ревью плана";
                case "PLAN_REVISION" -> "Доработка плана";
                default -> "Анализ";
            };
        }
    }

    String summary(ProjectService.Status status) {
        if (status.paused()) return "Проект на паузе · /resume.";
        if (!worker || !window.enabled()) return "Планировщик отключён. Проверьте TASK_WORKER_ENABLED и PROJECT_SCHEDULER_ENABLED.";
        if (status.syncing()) return "Жду завершения синхронизации с GitHub.";
        if (status.lastError() != null || status.lastSuccessAt() == null
                || status.lastSuccessAt().isBefore(window.freshSince(Instant.now()).toInstant())) {
            return "Жду свежего снимка GitHub · /sync.";
        }
        if (status.approved() == 0) return "Жду одобрения открытых задач владельцем.";
        var proposed = next();
        if (proposed == null) {
            boolean busy = Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM tasks WHERE source<>'BACKGROUND' AND status IN ('QUEUED','RUNNING'))
                    """, Boolean.class));
            if (busy) return "Приоритет у поручения владельца.";
            return "Сейчас нет свободного шага для запуска.";
        }
        var decision = admission.check(proposed.purpose());
        return "Далее · " + proposed.action() + " · №"
                + proposed.number() + " · ред. " + proposed.revision()
                + "\n" + (decision.ready() ? "Предварительный выбор · " : "") + decision.detail();
    }

    Step next() { return next(false); }

    private Step next(boolean skipAstra) {
        return db.query("""
                SELECT q.project_id,q.number,q.revision,q.decision_version,q.analysis_round,q.stage,q.analysis_id,q.author_model,q.feedback_id,q.rework_round
                FROM project_dispatchable q
                WHERE q.owner_id=? AND lower(q.repository)=lower(?) AND q.last_success_at>=?
                  AND q.status IS NULL AND (NOT ? OR q.stage='ANALYSIS'
                      OR (q.stage='PLAN_REVIEW' AND q.author_model<>?)
                      OR (q.stage='PLAN_REVISION' AND q.author_model=?))
                  AND NOT EXISTS (SELECT 1 FROM tasks t WHERE t.status='RUNNING'
                      OR (t.status='QUEUED' AND t.source<>'BACKGROUND'))
                  AND NOT EXISTS (SELECT 1 FROM project_dispatchable a WHERE a.project_id=q.project_id
                      AND a.status='QUEUED')
                ORDER BY CASE q.priority WHEN 'P0' THEN 0 WHEN 'P1' THEN 1 WHEN 'P2' THEN 2 ELSE 3 END,
                         q.rework_round DESC, q.analysis_round DESC, q.number LIMIT 1
                """, (rs, i) -> new Step(rs.getObject(1, UUID.class), rs.getInt(2), rs.getInt(3),
                        rs.getLong(4), rs.getInt(5), rs.getString(6),
                        "PLAN_REVIEW".equals(rs.getString(6)) ? rs.getObject(7, UUID.class) : null,
                        "PLAN_REVISION".equals(rs.getString(6)) ? rs.getObject(9, UUID.class) : null,
                        rs.getInt(10), PlanRouting.planPurpose(rs.getString(6), rs.getString(8))),
                window.owner(), window.repository(), window.freshSince(Instant.now()), skipAstra,
                PlanRouting.planningRoute(Purpose.PLAN_REVIEW_SOL, true),
                PlanRouting.planningRoute(Purpose.PLAN_REVISION_SOL, true)).stream().findFirst().orElse(null);
    }

    void tick() {
        if (!worker || !window.enabled()) return;
        retireObsolete();
        enqueue(false);
    }

    private void enqueue(boolean skipAstra) {
        Step proposed = next(skipAstra);
        if (proposed == null) return;
        // No network access or model metadata probes while holding the project lock.
        var decision = admission.check(proposed.purpose());
        if (!decision.ready()) {
            if (!skipAstra && (proposed.purpose() == Purpose.PLAN_REVIEW_ASTRA ||
                    proposed.purpose() == Purpose.PLAN_REVISION_ASTRA)) enqueue(true);
            return;
        }
        Boolean queued = tx.execute(status -> {
            db.queryForObject("SELECT id FROM github_projects WHERE id=? FOR UPDATE", UUID.class, proposed.project());
            if (!proposed.equals(next(skipAstra)) || window.waitReason(Instant.now()) != null) return false;
            UUID id = window.owner();
            db.update("""
                    INSERT INTO conversations(id,owner_id,workspace_id,title,project_id)
                    VALUES (gen_random_uuid(),?,?, 'Проект',?) ON CONFLICT (project_id) DO NOTHING
                    """, id, owner.workspaceFor(id).orElseThrow(), proposed.project());
            var chat = db.queryForObject("SELECT id FROM conversations WHERE project_id=? AND owner_id=?",
                    UUID.class, proposed.project(), id);
            String key = "project:" + proposed.project() + ":" + proposed.number() + ":" + proposed.revision()
                    + ":" + proposed.stage() + ":" + proposed.version() + ":" + proposed.round()
                    + (proposed.rework() == 0 ? "" : ":fix:" + proposed.rework());
            String instruction = switch (proposed.stage()) {
                case "PLAN_REVISION" -> "Доработай план Issue №";
                case "PLAN_REVIEW" -> "Проверь план Issue №";
                default -> "Проанализируй требования Issue №";
            };
            var job = tasks.submitBackground(id, chat, instruction + proposed.number(),
                    key, window.stepLimit());
            db.update("""
                    INSERT INTO project_task_links(task_id,project_id,number,revision,stage,decision_version,analysis_round,
                                                   review_of,revision_of,rework_round)
                    VALUES (?,?,?,?,?,?,?,?,?,?)
                    """, job.getId(), proposed.project(), proposed.number(), proposed.revision(), proposed.stage(),
                    proposed.version(), proposed.round(), proposed.reviewOf(), proposed.revisionOf(), proposed.rework());
            db.update("UPDATE tasks SET background_purpose=? WHERE id=?", proposed.purpose().name(), job.getId());
            return true;
        });
        if (Boolean.TRUE.equals(queued)) {
            LOG.info("Project step queued issue={} revision={} stage={} plannedModel={}",
                    proposed.number(), proposed.revision(), proposed.stage(), decision.detail());
        }
    }

    private void retireObsolete() {
        // Keep history for audit. A temporary pause or a failed sync never invalidates an approval.
        db.update("""
                UPDATE tasks t SET status='FAILED', started_at=now(), deadline=now()+interval '1 second',
                    finished_at=now(), pause_reason=NULL, resume_at=NULL,
                    error='{"code":"CONFLICT","message":"Project approval superseded","retryable":false}'::jsonb
                FROM project_task_links l JOIN github_projects p ON p.id=l.project_id
                WHERE t.id=l.task_id AND t.status='QUEUED' AND l.decision_version IS NOT NULL
                  AND p.owner_id=? AND lower(p.repository)=lower(?)
                  AND NOT EXISTS (SELECT 1 FROM project_backlog b JOIN project_issue_versions v
                      USING (project_id,number,revision)
                      WHERE b.project_id=l.project_id AND b.number=l.number AND b.revision=l.revision
                        AND b.decision='APPROVED' AND v.decision_version=l.decision_version)
                """, window.owner(), window.repository());
    }
}
