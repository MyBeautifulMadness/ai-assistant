package com.aiassistant.budget;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;

@Component
public class OwnerActivity {
    private final JdbcTemplate db;
    private final ZoneId zone;
    private final LocalTime start;
    private final LocalTime end;
    private final Duration idle;

    public OwnerActivity(JdbcTemplate db, @Value("${assistant.budget.zone}") String zone,
            @Value("${assistant.budget.owner-start}") String start,
            @Value("${assistant.budget.owner-end}") String end,
            @Value("${assistant.budget.owner-idle}") Duration idle) {
        this.db = db;
        this.zone = ZoneId.of(zone);
        this.start = LocalTime.parse(start);
        this.end = LocalTime.parse(end);
        if (idle.isNegative() || idle.isZero() || idle.compareTo(Duration.ofDays(1)) > 0) {
            throw new IllegalArgumentException("Owner idle period must be positive and at most one day");
        }
        this.idle = idle;
    }

    boolean expected(Instant now) {
        LocalTime time = now.atZone(zone).toLocalTime();
        return start.isBefore(end) ? !time.isBefore(start) && time.isBefore(end)
                : !time.isBefore(start) || time.isBefore(end);
    }

    // Runs inside the same transaction as a new CLI/Telegram task. A retry of the same
    // idempotency key and read-only commands must not renew the owner's session.
    public void recordRequest(Instant at) {
        Timestamp stamp = Timestamp.from(at);
        db.update("""
                INSERT INTO llm_owner_activity AS a (last_request, extra_since) VALUES (?, ?)
                ON CONFLICT (singleton) DO UPDATE SET
                    last_request = greatest(a.last_request, excluded.last_request),
                    extra_since = CASE
                        WHEN a.last_request <= ? THEN excluded.extra_since
                        WHEN excluded.last_request <= a.last_request - (? * interval '1 millisecond') THEN a.extra_since
                        ELSE least(a.extra_since, excluded.extra_since)
                    END
                """, stamp, expected(at) ? null : stamp, Timestamp.from(at.minus(idle)), idle.toMillis());
    }

    record Status(boolean busy, Instant extraSince, Instant extraUntil) {
        static final Status INACTIVE = new Status(false, null, null);
    }

    Status status(Instant now) {
        return db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM tasks WHERE source IN ('CLI','TELEGRAM')
                               AND status IN ('QUEUED','RUNNING')) AS busy, last_request, extra_since
                FROM (VALUES (true)) AS s(singleton) LEFT JOIN llm_owner_activity USING (singleton)
                """, (rs, row) -> {
            boolean busy = rs.getBoolean("busy");
            Timestamp since = rs.getTimestamp("extra_since");
            if (since != null) {
                Instant until = rs.getTimestamp("last_request").toInstant().plus(idle);
                if (now.isBefore(until)) return new Status(busy, since.toInstant(), until);
            }
            return new Status(busy, null, null);
        });
    }
}
