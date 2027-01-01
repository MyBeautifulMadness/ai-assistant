package com.aiassistant.budget;

import com.aiassistant.budget.subscription.SubscriptionLimits;
import com.aiassistant.budget.subscription.SubscriptionLimits.Window;
import com.aiassistant.budget.SubscriptionPace.Trend;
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
import java.util.ArrayList;
import java.util.List;

import static com.aiassistant.budget.SubscriptionPace.State.*;

@Component
class SubscriptionPacer {
    static final long MIN_INTERVAL = 30;
    private static final long FIVE_HOURS = 5 * 3600;
    private static final long WEEK = 7 * 86400;
    private static final int HISTORY_SIZE = 24;
    private static final int MIN_SAMPLES = 6;
    private static final int CONSERVATIVE_POINTS = 5;
    private static final long MAX_POST_DELAY = 120;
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

    record Change(Window before, Window after, Trend trend) {
        Change(Window before, Window after) { this(before, after, null); }
        int drop() { return after.usedPercent() - before.usedPercent(); }
    }
    record History(boolean inFlight, Instant lastFinished, Instant lastStart, Change fiveHour, Change weekly) {}
    private record Step(String name, long seconds, Instant next, Trend trend) {}

    SubscriptionPace assess(SubscriptionLimits limits, Instant now) {
        var sample = limits.sample();
        if (limits.state() != SubscriptionLimits.State.CURRENT || sample == null
                || sample.observedAt().isAfter(now) || sample.observedAt().plusSeconds(MIN_INTERVAL).isBefore(now)
                || !valid(sample.fiveHour(), now, FIVE_HOURS) || !valid(sample.weekly(), now, WEEK)) {
            return new SubscriptionPace(limits.state() == SubscriptionLimits.State.DISABLED ? DISABLED : NO_DATA,
                    reserve, null, null, null, 0, null, null);
        }
        History history = history(now, sample);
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
                step.seconds(), step.name(), wait ? next : null, shortStep.trend(), weekStep.trend());
    }

    private Step step(String name, Window w, int free, long duration, Instant now, Instant start, Change change) {
        // Relative pace: at half the time and half the spendable points, keep the nominal interval.
        // Anchor at the previous start so repeated reads do not push the deadline forward.
        Instant anchor = start == null || start.isBefore(w.resetsAt().minusSeconds(duration + 60)) ? now : start;
        long remaining = schedule.workingMillis(anchor, w.resetsAt()) / 1000;
        long interval = Math.ceilDiv(normalInterval * (100 - reserve) * remaining, duration * free);
        // Spread the meter's 0/1-point ticks over comparable calls, including the zeroes.
        // Near the reserve, smoothing can only lengthen a pause, never discount an actual drop.
        Trend trend = null;
        if (start != null && change != null && sameWindow(change.before(), w) && sameWindow(change.after(), w)) {
            int beforeFree = change.before().getRemainingPercent() - reserve;
            int drop = change.drop();
            if (beforeFree > 0 && drop >= 0) {
                if ((drop == 0 || drop == 1 && free > CONSERVATIVE_POINTS) && change.trend() != null
                        && change.trend().samples() >= MIN_SAMPLES) trend = change.trend();
                long points = trend == null ? drop : trend.points();
                long calls = trend == null ? 1 : trend.samples();
                interval = Math.max(interval, Math.ceilDiv(remaining * points, beforeFree * calls));
            }
        }
        long seconds = Math.max(MIN_INTERVAL, Math.min(remaining, interval));
        Instant next = schedule.afterWork(anchor, w.resetsAt(), seconds * 1000);
        // A reset must not postpone work until the next reset just because the old start predates this window.
        if (start != null && !anchor.equals(start)) next = start.plusSeconds(MIN_INTERVAL);
        return new Step(name, seconds, next, trend);
    }

    private static boolean sameWindow(Window a, Window b) {
        return a != null && a.resetsAt() != null
                && Duration.between(a.resetsAt(), b.resetsAt()).abs().compareTo(Duration.ofSeconds(60)) <= 0;
    }

    // Both readings of a historical pair must describe the same window. We can reuse
    // its granularity across resets, but never subtract counters on opposite sides of one.
    private record Pair(Instant beforeAt, Instant afterAt, boolean eligible, Change shortChange, Change weekChange) {
        boolean usable(boolean weekly) {
            if (!eligible) return false;
            var change = weekly ? weekChange : shortChange;
            long duration = weekly ? WEEK : FIVE_HOURS;
            return valid(change.before(), beforeAt, duration) && valid(change.after(), afterAt, duration)
                    && sameWindow(change.before(), change.after()) && change.drop() >= 0 && change.drop() <= 1;
        }
    }

    private static Change estimate(List<Pair> pairs, boolean weekly) {
        if (pairs.isEmpty()) return null;
        var current = pairs.getFirst();
        var last = weekly ? current.weekChange() : current.shortChange();
        if (!current.usable(weekly)) return last;
        int samples = 0, points = 0;
        for (var pair : pairs) {
            if (!pair.usable(weekly)) continue;
            samples++;
            points += (weekly ? pair.weekChange() : pair.shortChange()).drop();
        }
        return new Change(last.before(), last.after(), new Trend(samples, points));
    }

    // Single snapshot under the budget day lock. Use only this model's recent background
    // calls. Owner calls still participate in the in-flight and freshness barriers.
    private History history(Instant now, SubscriptionLimits.Sample sample) {
        String route = ModelTariff.ASTRA.route();
        String sol = ModelTariff.SOL.route();
        Timestamp since = Timestamp.from(now.minusSeconds(WEEK));
        return db.query("""
                WITH last_model AS (
                    SELECT model FROM llm_budget_calls
                    WHERE model IN (?, ?) AND workload='BACKGROUND' AND started_at >= ?
                    ORDER BY started_at DESC, id DESC LIMIT 1
                )
                SELECT EXISTS (SELECT 1 FROM codex_limit_samples WHERE observed_at > ?) AS newer,
                       EXISTS (SELECT 1 FROM llm_budget_calls WHERE model IN (?, ?) AND state = 'HELD'
                               AND task_deadline > ?) AS in_flight,
                       (SELECT max(finished_at) FROM llm_budget_calls
                        WHERE model IN (?, ?) AND state IN ('SETTLED','UNKNOWN')) AS finished,
                       b.started_at,b.finished_at,pre.observed_at AS pre_at,post.observed_at AS post_at,
                       b.state='SETTLED' AND b.operation='CHAT' AND b.cost_usd>0
                           AND pre.plan=? AND post.plan=pre.plan
                           AND NOT EXISTS (
                               SELECT 1 FROM llm_budget_calls other
                               WHERE other.model IN (?, ?) AND other.id<>b.id AND other.state<>'REJECTED'
                                 AND other.started_at >= pre.observed_at AND other.started_at < post.observed_at
                           ) AS eligible,
                       pre.five_hour_used AS pre_short, pre.five_hour_reset AS pre_short_reset,
                       pre.weekly_used AS pre_week, pre.weekly_reset AS pre_week_reset,
                       post.five_hour_used AS post_short, post.five_hour_reset AS post_short_reset,
                       post.weekly_used AS post_week, post.weekly_reset AS post_week_reset
                FROM (VALUES (1)) AS seed(n)
                LEFT JOIN LATERAL (
                    SELECT id,started_at,finished_at,state,operation,cost_usd FROM llm_budget_calls
                    WHERE model=(SELECT model FROM last_model) AND workload='BACKGROUND' AND started_at >= ?
                    ORDER BY started_at DESC, id DESC LIMIT ?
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
                ORDER BY b.started_at DESC, b.id DESC
                """, rs -> {
                    if (!rs.next() || rs.getBoolean("newer")) return null;
                    boolean inFlight = rs.getBoolean("in_flight");
                    Instant finished = instant(rs, "finished"), start = instant(rs, "started_at");
                    var pairs = new ArrayList<Pair>();
                    if (start != null) do {
                        Instant before = instant(rs, "pre_at"), after = instant(rs, "post_at");
                        Instant end = instant(rs, "finished_at");
                        boolean eligible = rs.getBoolean("eligible") && before != null && after != null && end != null
                                && !before.plusSeconds(MIN_INTERVAL).isBefore(instant(rs, "started_at"))
                                && !after.isAfter(end.plusSeconds(MAX_POST_DELAY));
                        pairs.add(new Pair(before, after, eligible, change(rs, "short"), change(rs, "week")));
                    } while (rs.next());
                    return new History(inFlight, finished, start, estimate(pairs, false), estimate(pairs, true));
                }, route, sol, since, Timestamp.from(sample.observedAt()), route, sol, Timestamp.from(now), route, sol,
                sample.plan(), route, sol, since, HISTORY_SIZE);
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
