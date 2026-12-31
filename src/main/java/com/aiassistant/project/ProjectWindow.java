package com.aiassistant.project;

import com.aiassistant.config.OwnerIdentity;
import com.aiassistant.host.HostRecovery;
import com.aiassistant.host.HostSchedule;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** The scheduler and the queue must agree even after a restart with another repository configured. */
@Component
public final class ProjectWindow {
    private final Instant startup = Instant.now();
    private final HostRecovery recovery;
    private final HostSchedule hours;
    private final Duration freshness;
    private final boolean enabled;
    private final boolean development, codeReview, ideas;
    private final String repository;
    private final UUID owner;
    private final Duration deadline;

    ProjectWindow(OwnerIdentity identity, HostSchedule hours, HostRecovery recovery,
            @Value("${assistant.project.repository:}") String repository,
            @Value("${assistant.project.sync-interval:15m}") Duration syncInterval,
            @Value("${assistant.project.scheduler-enabled:true}") boolean enabled,
            @Value("${assistant.project.development-enabled:false}") boolean development,
            @Value("${assistant.project.code-review-enabled:false}") boolean codeReview,
            @Value("${assistant.project.ideas-enabled:false}") boolean ideas,
            @Value("${assistant.task.deadline:5m}") Duration deadline) {
        this.ideas = ideas;
        this.development = development;
        this.codeReview = codeReview;
        this.hours = hours;
        this.recovery = recovery;
        this.repository = repository.strip();
        this.owner = identity.configuredOwner().orElse(null);
        this.enabled = enabled && owner != null && !this.repository.isEmpty();
        this.freshness = syncInterval.plusMinutes(2);
        this.deadline = deadline;
    }

    public String repository() { return enabled ? repository : ""; }
    public UUID owner() { return owner; }
    boolean enabled() { return enabled; }
    public boolean codeReviewEnabled() { return developmentEnabled() && codeReview; }
    public boolean developmentEnabled() { return enabled && development; }
    public boolean ideasEnabled() { return enabled && ideas; }
    Duration stepLimit() { return deadline; }
    Instant nextStart(Instant now) { return hours.nextStart(now); }

    public Timestamp freshSince(Instant now) {
        Instant earliest = now.minus(freshness);
        if (startup.isAfter(earliest)) earliest = startup;
        var gap = recovery.status().lastGapAt();
        return Timestamp.from(gap != null && gap.isAfter(earliest) ? gap : earliest);
    }

    String waitReason(Instant now) {
        if (!enabled) return "Автозапуск проекта отключён.";
        if (!hours.fits(now, deadline)) return "Жду рабочего окна ПК с запасом на весь шаг.";
        if (!recovery.backgroundReady(now)) return "Жду готовности сервисов · /host.";
        return null;
    }
}
