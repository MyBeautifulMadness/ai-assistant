package com.aiassistant.budget;

import com.aiassistant.host.HostRecovery;
import com.aiassistant.host.HostSchedule;
import com.aiassistant.project.ProjectWindow;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Only observe the current five-minute slot. Never backfill sleep, downtime or missing monitoring. */
@Component
@ConditionalOnProperty(name = "assistant.task.worker.enabled", havingValue = "true")
class BackgroundSampler {
    static final int SLOT_SECONDS = 300;
    private final JdbcTemplate db;
    private final HostSchedule schedule;
    private final HostRecovery health;
    private final ProjectWindow project;
    private final ZoneId zone;
    private final java.util.concurrent.ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("background-utilization").factory());
    private long lastSlot = Long.MIN_VALUE;

    BackgroundSampler(JdbcTemplate db, HostSchedule schedule, HostRecovery health, ProjectWindow project,
                      @Value("${assistant.budget.zone}") String zone) {
        this.project = project;
        this.db = db;
        this.schedule = schedule;
        this.health = health;
        this.zone = ZoneId.of(zone);
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        timer.scheduleWithFixedDelay(() -> {
            try {
                tick(Instant.now());
            } catch (RuntimeException failure) {
                LoggerFactory.getLogger(BackgroundSampler.class).warn("Background sample unavailable ({})",
                        failure.getClass().getSimpleName());
            }
        }, 15, 60, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() { timer.shutdownNow(); }

    void tick(Instant now) {
        long slot = Math.floorDiv(now.getEpochSecond(), SLOT_SECONDS);
        if (slot == lastSlot || !schedule.currentOrNext(now).accepts(now)) return;
        var report = health.status();
        boolean healthy = health.backgroundReady(now) && (!report.enabled() || report.codex() == HostRecovery.State.UP);
        db.update("""
                INSERT INTO background_observations (budget_day,slot,healthy,demand,owner_busy)
                SELECT ?, ?, ? AND NOT EXISTS (SELECT 1 FROM tasks WHERE source='BACKGROUND'
                        AND status='QUEUED' AND pause_reason='LLM_UNAVAILABLE'),
                    EXISTS (SELECT 1 FROM tasks t WHERE source='BACKGROUND' AND status IN ('QUEUED','RUNNING')
                            AND NOT EXISTS (SELECT 1 FROM project_task_links l WHERE l.task_id=t.id)
                            AND NOT EXISTS (SELECT 1 FROM project_idea_runs r WHERE r.task_id=t.id))
                    OR EXISTS (SELECT 1 FROM project_idea_dispatchable i JOIN tasks t ON t.id=i.task_id
                            WHERE ? AND i.owner_id=? AND lower(i.repository)=lower(?) AND i.last_success_at>=?
                            AND t.status IN ('QUEUED','RUNNING'))
                    OR EXISTS (SELECT 1 FROM project_dispatch_candidates q WHERE owner_id=? AND lower(repository)=lower(?)
                            AND (q.status IS NULL OR q.status IN ('QUEUED','RUNNING') OR (q.stage='REVIEW' AND q.status='SUCCEEDED'))
                            AND last_success_at>=? AND (q.stage<>'DEVELOPMENT' OR ?)
                            AND ((q.stage<>'REVIEW' AND q.code_round=0) OR ?)
                            AND NOT EXISTS (SELECT 1 FROM project_task_links l
                                WHERE l.task_id=q.task_id AND l.rereview_of IS NOT NULL)),
                    EXISTS (SELECT 1 FROM tasks WHERE source<>'BACKGROUND' AND status IN ('QUEUED','RUNNING'))
                ON CONFLICT DO NOTHING
                """, LocalDate.ofInstant(now, zone), slot, healthy, project.ideasEnabled(), project.owner(),
                project.repository(),project.freshSince(now),project.owner(), project.repository(),
                project.freshSince(now), project.developmentEnabled(), project.codeReviewEnabled());
        lastSlot = slot;
    }
}
