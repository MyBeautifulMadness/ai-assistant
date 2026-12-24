package com.aiassistant.budget.subscription;

import com.aiassistant.budget.subscription.SubscriptionLimits.Sample;
import com.aiassistant.budget.subscription.SubscriptionLimits.State;
import com.aiassistant.budget.subscription.SubscriptionLimits.Window;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

@Service
public class SubscriptionMonitor {
    private static final Logger LOG = LoggerFactory.getLogger(SubscriptionMonitor.class);
    private final CodexLimitsClient client;
    private final JdbcTemplate db;
    private final String zone;
    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();
    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("subscription-monitor").factory());
    private volatile Sample latest;
    private volatile Instant lastWithoutIdea;
    private Instant nextAttempt = Instant.MIN;
    private volatile boolean failed;

    @Autowired
    SubscriptionMonitor(CodexLimitsClient client, JdbcTemplate db, @Value("${assistant.budget.zone}") String zone) {
        this(client, db, zone, Clock.systemUTC());
    }

    SubscriptionMonitor(CodexLimitsClient client, JdbcTemplate db, String zone, Clock clock) {
        this.client = client;
        this.db = db;
        this.zone = zone;
        this.clock = clock;
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (client.enabled()) poller.scheduleWithFixedDelay(this::refresh, 0, 5, TimeUnit.MINUTES);
    }

    @PreDestroy
    void stop() {
        poller.shutdownNow();
    }

    public SubscriptionLimits current() {
        if (!client.enabled()) return new SubscriptionLimits(State.DISABLED, zone, null, null);
        refresh();
        Sample value = latest;
        Instant now = clock.instant();
        State state;
        if (lock.isLocked()) state = State.LOADING;
        else if (value == null) state = failed ? State.UNAVAILABLE : State.LOADING;
        else if (failed || value.expired(now) || value.observedAt().plusSeconds(360).isBefore(now)) state = State.STALE;
        else state = State.CURRENT;
        return new SubscriptionLimits(state, zone, value, lastWithoutIdea);
    }

    // Concurrent readers share the last observation. Never wait here with a budget row locked.
    private void refresh() {
        if (!lock.tryLock()) return;
        try {
            if (clock.instant().isBefore(nextAttempt)) return;
            Instant observedAt = clock.instant();
            nextAttempt = observedAt.plusSeconds(30);
            if (latest == null) restore();
            // A poll that started before a generation finished cannot confirm its consumption.
            var data = client.read();
            var sample = new Sample(observedAt, data.plan(), data.fiveHour(), data.weekly(), ideaRunning());
            db.update("""
                    INSERT INTO codex_limit_samples (observed_at, plan, five_hour_used, five_hour_reset,
                            weekly_used, weekly_reset, idea_running) VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, Timestamp.from(sample.observedAt()), sample.plan(), used(sample.fiveHour()), reset(sample.fiveHour()),
                    used(sample.weekly()), reset(sample.weekly()), sample.ideaRunning());
            if (Boolean.FALSE.equals(sample.ideaRunning())) lastWithoutIdea = sample.observedAt();
            latest = sample;
            failed = false;
        } catch (IOException | RuntimeException error) {
            // RPC errors and malformed output can include account details.
            if (!failed) LOG.warn("Cannot refresh Codex limits ({})", error.getClass().getSimpleName());
            failed = true;
        } finally {
            lock.unlock();
        }
    }

    private void restore() {
        lastWithoutIdea = db.queryForObject("""
                SELECT max(observed_at) AS last_seen FROM codex_limit_samples WHERE idea_running IS FALSE
                """, (rs, row) -> instant(rs, "last_seen"));
        latest = db.query("""
                SELECT * FROM codex_limit_samples ORDER BY observed_at DESC LIMIT 1
                """, (rs, row) -> new Sample(instant(rs, "observed_at"), rs.getString("plan"),
                window(rs, "five_hour"), window(rs, "weekly"), rs.getObject("idea_running", Boolean.class)))
                .stream().findFirst().orElse(null);
    }

    private static Boolean ideaRunning() {
        if (!System.getProperty("os.name").startsWith("Windows")) return null;
        // Record only whether IntelliJ was present at measurement time, never its arguments or windows.
        try (var processes = ProcessHandle.allProcesses()) {
            return processes.map(p -> p.info().command().orElse("")).filter(s -> !s.isEmpty())
                    .map(s -> Path.of(s).getFileName().toString())
                    .anyMatch(name -> name.equalsIgnoreCase("idea64.exe") || name.equalsIgnoreCase("idea.exe"));
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static Window window(ResultSet rs, String key) throws SQLException {
        int used = rs.getInt(key + "_used");
        return rs.wasNull() ? null : new Window(used, instant(rs, key + "_reset"));
    }

    private static Integer used(Window window) {
        return window == null ? null : window.usedPercent();
    }

    private static Timestamp reset(Window window) {
        return window == null || window.resetsAt() == null ? null : Timestamp.from(window.resetsAt());
    }
}
