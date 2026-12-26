package com.aiassistant.budget;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@Service
public class CbrRateService {
    private static final Logger LOG = LoggerFactory.getLogger(CbrRateService.class);
    private static final Duration RETRY = Duration.ofMinutes(15);
    private static final int HISTORY_BATCH = 3;
    private final JdbcTemplate db;
    private final CbrClient client;
    private final ZoneId zone;
    private final boolean enabled;
    private final java.util.concurrent.ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("cbr-usd").factory());
    private Instant nextCheck = Instant.MIN;

    public record Rate(LocalDate budgetDay, LocalDate effectiveDate, BigDecimal rubPerUsd, Instant fetchedAt) {}

    CbrRateService(JdbcTemplate db, CbrClient client, @Value("${assistant.budget.zone}") String zone,
                   @Value("${assistant.budget.cbr-enabled:true}") boolean enabled) {
        this.db = db;
        this.client = client;
        this.zone = ZoneId.of(zone);
        this.enabled = enabled;
    }

    /** A previous confirmed day is a temporary estimate. Never apply a later rate to an older report. */
    Rate forDay(LocalDate day) {
        return db.query("""
                SELECT budget_day, effective_date, rub_per_usd, fetched_at FROM cbr_usd_rates
                WHERE budget_day <= ? ORDER BY budget_day DESC LIMIT 1
                """, rs -> rs.next() ? new Rate(rs.getObject(1, LocalDate.class), rs.getObject(2, LocalDate.class),
                rs.getBigDecimal(3), rs.getTimestamp(4).toInstant()) : null, day);
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (enabled) timer.scheduleWithFixedDelay(() -> tick(Instant.now()), 0, 60, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        timer.shutdownNow();
    }

    // The timer only checks the wall clock while idle. After sleep it sees the new local day
    // even if the machine missed midnight. HTTP runs outside the report and any DB transaction.
    void tick(Instant now) {
        if (now.isBefore(nextCheck)) return;
        LocalDate today = now.atZone(zone).toLocalDate();
        Instant midnight = today.plusDays(1).atStartOfDay(zone).toInstant();
        try {
            Rate current = forDay(today);
            if (current == null || !current.budgetDay().equals(today)) load(today);
            var missing = db.queryForList("""
                    SELECT d.budget_day FROM llm_budget_days d LEFT JOIN cbr_usd_rates r USING (budget_day)
                    WHERE d.budget_day < ? AND r.budget_day IS NULL ORDER BY d.budget_day DESC LIMIT ?
                    """, LocalDate.class, today, HISTORY_BATCH);
            for (var day : missing) load(day);
            nextCheck = missing.size() < HISTORY_BATCH ? midnight : now.plusSeconds(60);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException error) {
            nextCheck = now.plus(RETRY).isBefore(midnight) ? now.plus(RETRY) : midnight;
            LOG.warn("CBR USD refresh failed ({}), next check at {}", error.getClass().getSimpleName(), nextCheck);
        }
    }

    private void load(LocalDate day) throws IOException, InterruptedException {
        var quote = client.fetch(day);
        if (db.update("""
                INSERT INTO cbr_usd_rates (budget_day, effective_date, rub_per_usd) VALUES (?, ?, ?)
                ON CONFLICT (budget_day) DO NOTHING
                """, day, quote.effectiveDate(), quote.rubPerUsd()) == 1) {
            LOG.info("Saved CBR USD rate for {} (effective {})", day, quote.effectiveDate());
        }
    }
}
