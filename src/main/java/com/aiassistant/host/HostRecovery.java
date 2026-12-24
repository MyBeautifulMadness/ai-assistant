package com.aiassistant.host;

import com.aiassistant.budget.subscription.SubscriptionLimits;
import com.aiassistant.budget.subscription.SubscriptionMonitor;
import com.aiassistant.gateway.ModelInfoService;
import com.aiassistant.interfaces.telegram.TelegramClient;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

@Component
public class HostRecovery {
    private static final Logger LOG = LoggerFactory.getLogger(HostRecovery.class);
    private static final Duration GAP = Duration.ofSeconds(90);
    private final boolean enabled;
    private final String zone;
    private final JdbcTemplate db;
    private final ModelInfoService models;
    private final TelegramClient telegram;
    private final SubscriptionMonitor subscription;
    private final java.util.concurrent.ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("host-recovery").factory());
    private volatile Instant heartbeat;
    private volatile Report report;
    private Instant checkAt = Instant.MIN;

    public HostRecovery(@Value("${assistant.host.recovery}") boolean enabled,
            @Value("${assistant.budget.zone}") String zone, JdbcTemplate db, ModelInfoService models,
            ObjectProvider<TelegramClient> telegram, SubscriptionMonitor subscription) {
        this.enabled = enabled;
        this.zone = zone;
        this.db = db;
        this.models = models;
        this.telegram = telegram.getIfAvailable();
        this.subscription = subscription;
        report = pending(null);
    }

    public enum State { UP, DOWN, OFF, CHECKING }

    public record Report(boolean enabled, String zone, Instant checkedAt, Instant lastGapAt,
                         State postgres, State liteLlm, State telegram, State codex) {
        private String time(Instant value) {
            return DateTimeFormatter.ofPattern("dd.MM HH:mm:ss").withZone(ZoneId.of(zone)).format(value);
        }

        public String getText() {
            if (!enabled) return "Автопроверка после сна выключена.";
            return "Проверка сервисов" + (checkedAt == null ? " идёт" : " " + time(checkedAt))
                    + "\nPostgreSQL · " + postgres + "\nLiteLLM · " + liteLlm
                    + "\nTelegram · " + telegram + "\nCodex · " + codex
                    + (lastGapAt == null ? "" : "\nПоследний перерыв в работе до " + time(lastGapAt));
        }

        boolean retry() {
            return postgres == State.DOWN || liteLlm == State.DOWN || telegram == State.DOWN || codex == State.DOWN
                    || codex == State.CHECKING;
        }
    }

    private Report pending(Instant gap) {
        return new Report(enabled, zone, null, gap, State.CHECKING, State.CHECKING,
                telegram == null ? State.OFF : State.CHECKING, State.CHECKING);
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (enabled) timer.scheduleWithFixedDelay(() -> {
            try {
                pulse(Instant.now());
            } catch (RuntimeException error) {
                LOG.warn("Host check interrupted ({})", error.getClass().getSimpleName());
            }
        }, 0, 10, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() { timer.shutdownNow(); }

    public Report status() { return report; }

    public boolean backgroundReady(Instant now) {
        if (!enabled) return true;
        var last = heartbeat;
        var r = report;
        return last != null && now.isBefore(last.plus(GAP)) && r.postgres() == State.UP && r.liteLlm() == State.UP;
    }

    void pulse(Instant now) {
        Instant last = heartbeat;
        boolean resumed = last != null && !now.isBefore(last.plus(GAP));
        if (resumed) {
            report = pending(now);
            checkAt = Instant.MIN;
            LOG.info("Checking services after a {} second gap", Duration.between(last, now).toSeconds());
            evictStaleConnections();
        }
        heartbeat = now;
        if (now.isBefore(checkAt)) return;
        State postgres = probe(() -> Integer.valueOf(1).equals(db.queryForObject("SELECT 1", Integer.class)));
        State lite = probe(models::available);
        State bot = telegram == null ? State.OFF : probe(telegram::reachable);
        State codex;
        try {
            var limits = subscription.current();
            codex = switch (limits.state()) {
                case DISABLED -> State.OFF;
                case LOADING -> State.CHECKING;
                case CURRENT -> State.UP;
                default -> State.DOWN;
            };
        } catch (RuntimeException unavailable) {
            codex = State.DOWN;
        }
        Report next = new Report(enabled, zone, now, report.lastGapAt(), postgres, lite, bot, codex);
        if (report.checkedAt() == null || report.retry() != next.retry()) {
            LOG.info("Service checks postgres={} litellm={} telegram={} codex={}", postgres, lite, bot, codex);
        }
        report = next;
        checkAt = now.plusSeconds(next.retry() ? 30 : 300);
    }

    private void evictStaleConnections() {
        try {
            DataSource source = db.getDataSource();
            if (source != null && source.isWrapperFor(HikariDataSource.class)) {
                var pool = source.unwrap(HikariDataSource.class).getHikariPoolMXBean();
                if (pool != null) pool.softEvictConnections();
            }
        } catch (SQLException | RuntimeException ignored) {
            LOG.warn("Connection pool refresh unavailable, validating PostgreSQL directly");
        }
    }

    private static State probe(BooleanSupplier request) {
        try {
            return request.getAsBoolean() ? State.UP : State.DOWN;
        } catch (RuntimeException unavailable) {
            return State.DOWN;
        }
    }
}
