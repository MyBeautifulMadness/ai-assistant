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
import java.time.format.DateTimeFormatter;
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
    private final ProjectDeveloper developer;
    private final boolean worker;
    private final ProjectIdeas ideas;
    private final java.time.ZoneId zone;
    private final String retryTask;
    private final String retryUnknownTask;
    private final java.util.concurrent.ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("project-scheduler").factory());

    ProjectScheduler(JdbcTemplate db, PlatformTransactionManager transactions, ProjectWindow window,
            OwnerIdentity owner, TaskService tasks, ProjectAdmission admission, ProjectDeveloper developer,
            ProjectIdeas ideas, @Value("${assistant.budget.zone}") String zone,
            @Value("${assistant.task.worker.enabled:false}") boolean worker,
            @Value("${assistant.project.development-retry-task:}") String retryTask,
            @Value("${assistant.project.development-retry-unknown-task:}") String retryUnknownTask) {
        this.db = db;
        this.tx = new TransactionTemplate(transactions);
        this.window = window;
        this.owner = owner;
        this.tasks = tasks;
        this.admission = admission;
        this.developer = developer;
        this.worker = worker;
        this.ideas=ideas;
        this.zone=java.time.ZoneId.of(zone);
        this.retryTask = retryTask.strip();
        this.retryUnknownTask = retryUnknownTask.strip();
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
                UUID reviewOf, UUID revisionOf, int rework, Purpose purpose, int turn, UUID verdict, UUID retryOf,
                String position, int correction, int fix, UUID unchecked, UUID contextSource, int contextRound,
                int codeRound, UUID codeStep, int codePart) {
        String action() {
            return switch (stage) {
                case "PLAN_REVIEW" -> "Ревью плана";
                case "REVIEW" -> "Ревью кода Astra · проход " + (codeRound+1) + " · часть " + codePart;
                case "PLAN_REVISION" -> "Доработка плана";
                case "DEVELOPMENT" -> unchecked != null ? "Проверка предыдущего коммита" :
                        (contextRound>0 ? "Дополнение контекста " + contextRound + "/2"
                        : correction>0 ? "Исправление ответа " + correction + "/2"
                        : fix>0 ? "Исправление кода " + fix + "/2"
                        : codeRound>0 ? "Доработка после ревью " + codeRound + "/2"
                        : retryOf == null ? "Разработка" : "Повтор разработки") + " · " + position;
                default -> "Анализ";
            };
        }
    }

    String summary(ProjectService.Status status, DateTimeFormatter time) {
        if (status.paused()) return "Проект на паузе · /resume.";
        if (!worker || !window.enabled()) return "Планировщик отключён. Проверьте TASK_WORKER_ENABLED и PROJECT_SCHEDULER_ENABLED.";
        if (status.syncing()) return "Жду завершения синхронизации с GitHub.";
        if (status.lastError() != null || status.lastSuccessAt() == null
                || status.lastSuccessAt().isBefore(window.freshSince(Instant.now()).toInstant())) {
            return "Жду свежего снимка GitHub · /sync.";
        }
        if (status.approved() == 0) return "Жду одобрения открытых задач владельцем."
                + (window.ideasEnabled() ? " Пополнение бэклога · /ideas" : "");
        var proposed = next();
        if (proposed == null) {
            if (window.developmentEnabled()) {
                var pending=developer.pendingCoverage();
                if (pending!=null) return localCheck("Повторная проверка покрытия",pending.target().number(),time);
            }
            boolean busy = Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM tasks WHERE source<>'BACKGROUND' AND status IN ('QUEUED','RUNNING'))
                    """, Boolean.class));
            if (busy) return "Приоритет у поручения владельца.";
            return "Сейчас нет свободного шага для запуска.";
        }
        if (proposed.unchecked()!=null) return localCheck("Промежуточная проверка текущего коммита",proposed.number(),time);
        var decision = admission.check(proposed.purpose());
        return "Далее · " + proposed.action() + " · №"
                + proposed.number() + " · ред. " + proposed.revision()
                + "\n" + (decision.ready() ? "Предварительный выбор · " : "") + decision.detail();
    }

    private String localCheck(String title, int number, DateTimeFormatter time) {
        var now=Instant.now();
        var reason=window.waitReason(now);
        var next=window.nextStart(now);
        return title + " · №" + number + (reason==null ? "" : "\n" + reason
                + (next.isAfter(now) ? " Ближайшее окно с " + time.format(next) + "." : ""));
    }

    Step next() { return next(false); }

    boolean codeReviewEnabled() { return window.codeReviewEnabled(); }
    boolean developmentEnabled() { return window.developmentEnabled(); }

    private Step next(boolean skipAstra) {
        return db.query("""
                SELECT q.project_id,q.number,q.revision,q.decision_version,q.analysis_round,q.stage,q.analysis_id,q.author_model,
                       q.feedback_id,q.rework_round,q.dev_turn,
                       CASE WHEN q.status='FAILED' OR q.dev_outcome='CONTEXT' OR (q.status IS NULL AND saved.intermediate_passed IS FALSE)
                            THEN q.task_id END,
                       pos.plan_step,pos.part_index,pos.part_count,pos.repair_number,
                       CASE WHEN q.dev_outcome='CONTEXT' THEN latest.dev_correction
                            WHEN q.status='FAILED' THEN latest.dev_correction +
                            CASE WHEN q.error_code='PATCH_REJECTED' THEN 1 ELSE 0 END ELSE 0 END AS correction,
                       CASE WHEN q.status='FAILED' OR q.dev_outcome='CONTEXT' THEN latest.dev_fix
                            WHEN saved.intermediate_passed IS FALSE THEN latest.dev_fix+1 ELSE 0 END AS fix,
                       CASE WHEN q.status IS NULL AND q.dev_outcome='STEP' AND saved.verified_at IS NULL
                            THEN saved.task_id END AS unchecked,
                       req.task_id AS context_source,coalesce(req.round_no,0) AS context_round,
                       q.code_round,q.code_step,q.code_part
                FROM project_dispatch_candidates q
                LEFT JOIN project_task_links latest ON latest.task_id=q.task_id
                LEFT JOIN project_development_steps saved ON saved.task_id=q.task_id
                LEFT JOIN project_context_requests req ON req.task_id=CASE
                    WHEN q.dev_outcome='CONTEXT' THEN q.task_id
                    WHEN q.status='FAILED' THEN latest.dev_context_source END
                LEFT JOIN project_development_positions pos ON pos.dev_review=q.feedback_id AND pos.turn=q.dev_turn
                WHERE q.owner_id=? AND lower(q.repository)=lower(?) AND q.last_success_at>=?
                  AND (q.stage<>'DEVELOPMENT' OR ?)
                  AND ((q.stage<>'REVIEW' AND q.code_round=0) OR ?)
                  AND (q.status IS NULL OR (q.stage='REVIEW' AND q.status='SUCCEEDED') OR (
                      q.stage='DEVELOPMENT' AND ((q.status='FAILED' AND q.dev_outcome IS NULL)
                          OR (q.status='SUCCEEDED' AND q.dev_outcome='CONTEXT' AND req.task_id IS NOT NULL))
                      AND NOT EXISTS (SELECT 1 FROM project_task_links l WHERE l.dev_retry_of=q.task_id)
                      AND (SELECT count(*)=1 AND bool_and(c.workload='BACKGROUND'
                          AND c.operation='CHAT' AND c.routing_reason IN ('DEVELOPMENT','DEVELOPMENT_BELOW_10_PERCENT')
                          AND ((c.state='SETTLED' AND q.dev_outcome='CONTEXT')
                            OR (c.state='SETTLED' AND q.task_id::text=? AND l.dev_retry_of IS NULL
                                AND q.error_code IN ('LLM_PROTOCOL_ERROR','OUTPUT_LIMIT'))
                            OR (c.state='SETTLED' AND q.error_code='PATCH_REJECTED' AND l.dev_correction<2)
                            OR (c.state='UNKNOWN' AND q.task_id::text=? AND c.task_deadline<now() AND t.deadline<now()
                                AND q.error_code IN ('LLM_UNAVAILABLE','TIMEOUT','DEADLINE_EXCEEDED')
                                AND NOT EXISTS (SELECT 1 FROM llm_budget_calls prior
                                    WHERE prior.task_id=l.dev_retry_of AND prior.state='UNKNOWN'))))
                          FROM llm_budget_calls c JOIN project_task_links l ON l.task_id=c.task_id
                          JOIN tasks t ON t.id=l.task_id WHERE c.task_id=q.task_id)))
                  AND (NOT ? OR q.stage IN ('ANALYSIS','DEVELOPMENT')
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
                        rs.getInt(10), PlanRouting.planPurpose(rs.getString(6), rs.getString(8)), rs.getInt(11),
                        ("DEVELOPMENT".equals(rs.getString(6)) || "REVIEW".equals(rs.getString(6))) ? rs.getObject(9, UUID.class) : null, rs.getObject(12, UUID.class),
                        DevelopmentPlan.label(rs),rs.getInt("correction"),rs.getInt("fix"),rs.getObject("unchecked",UUID.class),
                        rs.getObject("context_source",UUID.class),rs.getInt("context_round"),rs.getInt("code_round"),
                        "REVIEW".equals(rs.getString(6)) ? rs.getObject("code_step",UUID.class) : null,
                        "REVIEW".equals(rs.getString(6)) ? rs.getInt("code_part") : 0),
                window.owner(), window.repository(), window.freshSince(Instant.now()), window.developmentEnabled(), window.codeReviewEnabled(),
                retryTask, retryUnknownTask, skipAstra,
                PlanRouting.planningRoute(Purpose.PLAN_REVIEW_SOL, true),
                PlanRouting.planningRoute(Purpose.PLAN_REVISION_SOL, true)).stream().findFirst().orElse(null);
    }

    void tick() {
        if (!worker || !window.enabled()) return;
        retireObsolete();
        enqueue(false);
        if (window.ideasEnabled()) ideas.publishOne();
    }

    private void enqueue(boolean skipAstra) {
        Step proposed = next(skipAstra);
        if (proposed == null) {
            if (!skipAstra && window.developmentEnabled() && window.waitReason(Instant.now())==null) {
                var pending=developer.pendingCoverage();
                if (pending!=null) {
                    var verification=developer.verifyCoverage(pending);
                    tx.executeWithoutResult(status -> {
                        db.queryForObject("SELECT id FROM github_projects WHERE id=? FOR UPDATE",UUID.class,pending.project());
                        if (window.waitReason(Instant.now())==null) developer.saveCoverage(pending,verification);
                    });
                    return;
                }
            }
            if (!skipAstra && window.ideasEnabled()) discover();
            return;
        }
        if (proposed.unchecked()!=null) {
            if (window.waitReason(Instant.now())==null) developer.checkPrevious(proposed.unchecked());
            return;
        }
        // No network access or model metadata probes while holding the project lock.
        var decision = admission.check(proposed.purpose());
        if (!decision.ready()) {
            if (!skipAstra && (proposed.purpose() == Purpose.REVIEW || proposed.purpose() == Purpose.PLAN_REVIEW_ASTRA ||
                    proposed.purpose() == Purpose.PLAN_REVISION_ASTRA)) enqueue(true);
            return;
        }
        Boolean queued = tx.execute(status -> {
            db.queryForObject("SELECT id FROM github_projects WHERE id=? FOR UPDATE", UUID.class, proposed.project());
            if (!proposed.equals(next(skipAstra)) || window.waitReason(Instant.now()) != null) return false;
            UUID id = window.owner();
            var chat=conversation(proposed.project(),id);
            String key = "project:" + proposed.project() + ":" + proposed.number() + ":" + proposed.revision()
                    + ":" + proposed.stage() + ":" + proposed.version() + ":" + proposed.round()
                    + (proposed.rework() == 0 ? "" : ":fix:" + proposed.rework());
            if (proposed.turn() > 0) key += ":dev:" + proposed.turn();
            if (proposed.codeRound()>0) key += ":code:" + proposed.codeRound();
            if (proposed.codeStep()!=null) key = "project:review:" + proposed.codeStep() + ":" + proposed.codePart();
            if (proposed.retryOf() != null) key = "project:dev-retry:" + proposed.retryOf();
            String instruction = switch (proposed.stage()) {
                case "PLAN_REVISION" -> "Доработай план Issue №";
                case "DEVELOPMENT", "REVIEW" -> proposed.action() + " · Issue №";
                case "PLAN_REVIEW" -> "Проверь план Issue №";
                default -> "Проанализируй требования Issue №";
            };
            var job = tasks.submitBackground(id, chat, instruction + proposed.number(),
                    key, window.stepLimit());
            db.update("""
                    INSERT INTO project_task_links(task_id,project_id,number,revision,stage,decision_version,analysis_round,
                                                   review_of,revision_of,rework_round,dev_turn,dev_review,dev_retry_of,dev_correction,dev_fix,dev_context_source,
                                                   code_round,code_step,code_part)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, job.getId(), proposed.project(), proposed.number(), proposed.revision(), proposed.stage(),
                    proposed.version(), proposed.round(), proposed.reviewOf(), proposed.revisionOf(), proposed.rework(),
                    proposed.turn(), proposed.verdict(), proposed.retryOf(),proposed.correction(),proposed.fix(),proposed.contextSource(),
                    proposed.codeRound(),proposed.codeStep(),proposed.codePart());
            db.update("UPDATE tasks SET background_purpose=? WHERE id=?", proposed.purpose().name(), job.getId());
            return true;
        });
        if (Boolean.TRUE.equals(queued)) {
            LOG.info("Project step queued issue={} revision={} stage={} plannedModel={}",
                    proposed.number(), proposed.revision(), proposed.stage(), decision.detail());
        }
    }

    private UUID conversation(UUID project, UUID id) {
        db.update("""
                INSERT INTO conversations(id,owner_id,workspace_id,title,project_id)
                VALUES (gen_random_uuid(),?,?, 'Проект',?) ON CONFLICT (project_id) DO NOTHING
                """,id,owner.workspaceFor(id).orElseThrow(),project);
        return db.queryForObject("SELECT id FROM conversations WHERE project_id=? AND owner_id=?",
                UUID.class,project,id);
    }

    private UUID idleProject(java.time.LocalDate day) {
        return db.query("""
                SELECT p.id FROM github_projects p WHERE p.owner_id=? AND lower(p.repository)=lower(?)
                    AND NOT p.paused AND p.sync_token IS NULL AND p.last_error IS NULL AND p.last_success_at>=?
                    AND NOT EXISTS (SELECT 1 FROM project_idea_runs r JOIN tasks t ON t.id=r.task_id
                        WHERE r.project_id=p.id AND (r.scan_day>=? OR t.status IN ('QUEUED','RUNNING')
                            OR t.started_at>=?))
                    AND NOT EXISTS (SELECT 1 FROM project_ideas i WHERE i.project_id=p.id
                        AND i.state IN ('PENDING','READY','POSTING','SENT','DENIED'))
                    AND NOT EXISTS (SELECT 1 FROM tasks WHERE status IN ('QUEUED','RUNNING'))
                """,(r,n)->r.getObject(1,UUID.class),window.owner(),window.repository(),
                window.freshSince(Instant.now()),day,java.sql.Timestamp.from(day.atStartOfDay(zone).toInstant()))
                .stream().findFirst().orElse(null);
    }

    private void discover() {
        var day=java.time.LocalDate.now(zone);
        var project=idleProject(day);
        if (project==null || !admission.check(Purpose.BACKLOG).ready()) return;
        tx.executeWithoutResult(status->{
            db.queryForObject("SELECT id FROM github_projects WHERE id=? FOR UPDATE",UUID.class,project);
            if (!project.equals(idleProject(day)) || next()!=null || window.waitReason(Instant.now())!=null) return;
            var id=window.owner();
            var chat=conversation(project,id);
            var job=tasks.submitBackground(id,chat,"Проверь пробелы в бэклоге",
                    "project:backlog:"+project+":"+day,window.stepLimit());
            db.update("INSERT INTO project_idea_runs(task_id,project_id,scan_day) VALUES (?,?,?)",
                    job.getId(),project,day);
            db.update("UPDATE tasks SET background_purpose='BACKLOG' WHERE id=?",job.getId());
        });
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
