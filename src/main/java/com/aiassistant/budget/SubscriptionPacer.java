package com.aiassistant.budget;

import com.aiassistant.budget.subscription.SubscriptionLimits;
import com.aiassistant.budget.subscription.SubscriptionLimits.Window;
import com.aiassistant.host.HostSchedule;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;

import static com.aiassistant.budget.SubscriptionPace.State.*;

@Component
class SubscriptionPacer {
    private static final long MIN_INTERVAL = 30;
    private static final long FIVE_HOURS = 5 * 3600;
    private static final long WEEK = 7 * 86400;
    private final JdbcTemplate db;
    private final int reserve;
    private final long normalInterval;
    private final HostSchedule schedule;

    HostSchedule schedule() { return schedule; }

    SubscriptionPacer(JdbcTemplate db, int reserve, Duration interval) {
        this(db, reserve, interval, new HostSchedule("UTC", "00:00", "00:00", Duration.ZERO));
    }

    @Autowired
    SubscriptionPacer(JdbcTemplate db, @Value("${assistant.budget.subscription-reserve-percent}") int reserve,
            @Value("${assistant.budget.background-interval}") Duration interval, HostSchedule schedule) {
        if (reserve < 15 || reserve > 100 || interval.toSeconds() < MIN_INTERVAL
                || interval.compareTo(Duration.ofDays(1)) > 0) {
            throw new IllegalArgumentException("Expected 15..100% subscription reserve and 30s..24h spacing");
        }
        this.db = db;
        this.schedule = schedule;
        this.reserve = reserve;
        this.normalInterval = interval.toSeconds();
    }

    record Change(Window before, Window after) {}
    record History(boolean inFlight, Instant lastFinished, Instant lastStart, Change fiveHour, Change weekly) {}
    private record Step(String name, long seconds, Instant next) {}

    SubscriptionPace assess(SubscriptionLimits limits, Instant now) {
        var sample = limits.sample();
        if (limits.state() != SubscriptionLimits.State.CURRENT || sample == null
                || sample.observedAt().isAfter(now) || sample.observedAt().plusSeconds(MIN_INTERVAL).isBefore(now)
                || !valid(sample.fiveHour(), now, FIVE_HOURS) || !valid(sample.weekly(), now, WEEK)) {
            return new SubscriptionPace(limits.state() == SubscriptionLimits.State.DISABLED ? DISABLED : NO_DATA,
                    reserve, null, null, null, 0, null, null);
        }
        History history = history(now, sample.observedAt());
        // A different worker already recorded a newer reading. Never approve a call
        // from the older process-local cache, even within its normal 30s lifetime.
        if (history == null) return new SubscriptionPace(NO_DATA, reserve, null, null, null, 0, null, null);
        return decide(sample, now, history);
    }

    private static boolean valid(Window w, Instant now, long duration) {
        return w != null && w.resetsAt() != null && w.resetsAt().isAfter(now)
                && !w.resetsAt().isAfter(now.plusSeconds(duration + 60));
    }

    SubscriptionPace decide(SubscriptionLimits.Sample sample, Instant now, History history) {
        int shortFree = Math.max(0, sample.fiveHour().getRemainingPercent() - reserve);
        int weekFree = Math.max(0, sample.weekly().getRemainingPercent() - reserve);
        Instant observed = sample.observedAt();
        if (shortFree == 0 || weekFree == 0) {
            boolean week = weekFree == 0 && (shortFree > 0
                    || sample.weekly().resetsAt().isAfter(sample.fiveHour().resetsAt()));
            return new SubscriptionPace(RESERVE, reserve, shortFree, weekFree, observed, 0,
                    week ? "неделя" : "5 часов", (week ? sample.weekly() : sample.fiveHour()).resetsAt());
        }
        if (history.inFlight() || history.lastFinished() != null && !observed.isAfter(history.lastFinished())) {
            return new SubscriptionPace(history.inFlight() ? IN_FLIGHT : NEED_SAMPLE, reserve, shortFree,
                    weekFree, observed, 0, null, null);
        }
        Step shortStep = step("5 часов", sample.fiveHour(), shortFree, FIVE_HOURS, now, history.lastStart(),
                history.fiveHour());
        Step weekStep = step("неделя", sample.weekly(), weekFree, WEEK, now, history.lastStart(), history.weekly());
        Step step = shortStep.next().isBefore(weekStep.next()) ? weekStep : shortStep;
        Instant next = history.lastStart() == null ? now : step.next();
        boolean wait = next.isAfter(now);
        return new SubscriptionPace(wait ? WAIT : READY, reserve, shortFree, weekFree, observed,
                step.seconds(), step.name(), wait ? next : null);
    }

    private Step step(String name, Window w, int free, long duration, Instant now, Instant start, Change change) {
        // Relative pace: at half the time and half the spendable points, keep the nominal interval.
        // Anchor at the previous start so repeated reads do not push the deadline forward.
        Instant anchor = start == null || start.isBefore(w.resetsAt().minusSeconds(duration + 60)) ? now : start;
        long remaining = schedule.workingMillis(anchor, w.resetsAt()) / 1000;
        long interval = Math.ceilDiv(normalInterval * (100 - reserve) * remaining, duration * free);
        // An observed drop includes other clients. Use it as pressure on the shared window,
        // never as the token cost of this task. Reset timestamps can jitter by a second.
        if (start != null && change != null && sameWindow(change.before(), w) && sameWindow(change.after(), w)) {
            int beforeFree = change.before().getRemainingPercent() - reserve;
            int drop = change.after().usedPercent() - change.before().usedPercent();
            if (drop > 0 && beforeFree > 0) {
                interval = Math.max(interval, Math.ceilDiv(remaining * drop, beforeFree));
            }
        }
        long seconds = Math.max(MIN_INTERVAL, Math.min(remaining, interval));
        Instant next = schedule.afterWork(anchor, w.resetsAt(), seconds * 1000);
        // A reset must not postpone work until the next reset just because the old start predates this window.
        if (start != null && !anchor.equals(start)) next = start.plusSeconds(MIN_INTERVAL);
        return new Step(name, seconds, next);
    }

    private static boolean sameWindow(Window a, Window b) {
        return a != null && a.resetsAt() != null
                && Duration.between(a.resetsAt(), b.resetsAt()).abs().compareTo(Duration.ofSeconds(60)) <= 0;
    }

    // Read after locking the budget day. No process-local counter: every worker sees the same
    // last start, including calls across midnight, and the same two surrounding observations.
    private History history(Instant now, Instant observedAt) {
        String route = ModelTariff.ASTRA.route();
        String sol = ModelTariff.SOL.route();
        return db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM codex_limit_samples WHERE observed_at > ?) AS newer,
                       EXISTS (SELECT 1 FROM llm_budget_calls WHERE model IN (?, ?) AND state = 'HELD'
                               AND task_deadline > ?) AS in_flight,
                       (SELECT max(finished_at) FROM llm_budget_calls
                        WHERE model IN (?, ?) AND state IN ('SETTLED','UNKNOWN')) AS finished,
                       b.started_at,
                       pre.five_hour_used AS pre_short, pre.five_hour_reset AS pre_short_reset,
                       pre.weekly_used AS pre_week, pre.weekly_reset AS pre_week_reset,
                       post.five_hour_used AS post_short, post.five_hour_reset AS post_short_reset,
                       post.weekly_used AS post_week, post.weekly_reset AS post_week_reset
                FROM (VALUES (1)) AS seed(n)
                LEFT JOIN LATERAL (
                    SELECT started_at, finished_at, state FROM llm_budget_calls
                    WHERE model IN (?, ?) AND workload = 'BACKGROUND' AND started_at >= ?
                    ORDER BY started_at DESC LIMIT 1
                ) b ON true
                LEFT JOIN LATERAL (
                    SELECT * FROM codex_limit_samples WHERE observed_at <= b.started_at
                    ORDER BY observed_at DESC LIMIT 1
                ) pre ON true
                LEFT JOIN LATERAL (
                    SELECT * FROM codex_limit_samples WHERE observed_at > b.finished_at
                    AND b.state IN ('SETTLED','UNKNOWN')
                    ORDER BY observed_at LIMIT 1
                ) post ON true
                """, (rs, row) -> rs.getBoolean("newer") ? null : new History(rs.getBoolean("in_flight"), instant(rs, "finished"),
                        instant(rs, "started_at"), change(rs, "short"), change(rs, "week")),
                Timestamp.from(observedAt), route, sol, Timestamp.from(now), route, sol, route, sol,
                Timestamp.from(now.minusSeconds(WEEK)));
    }

    private static Change change(ResultSet rs, String name) throws SQLException {
        return new Change(window(rs, "pre_" + name), window(rs, "post_" + name));
    }

    private static Window window(ResultSet rs, String name) throws SQLException {
        int used = rs.getInt(name);
        return rs.wasNull() ? null : new Window(used, instant(rs, name + "_reset"));
    }

    private static Instant instant(ResultSet rs, String name) throws SQLException {
        var value = rs.getTimestamp(name);
        return value == null ? null : value.toInstant();
    }
}
