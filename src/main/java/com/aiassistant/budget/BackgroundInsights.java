package com.aiassistant.budget;

import com.aiassistant.contracts.llm.ChatRequest.Purpose;
import com.aiassistant.host.HostSchedule;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static com.aiassistant.budget.BackgroundPlan.number;
import static java.math.BigDecimal.ZERO;

/** Read on demand by /budget, never within the reservation transaction. */
public record BackgroundInsights(List<Profile> profiles, List<Pending> pending, int completedToday,
                                 Recommendation recommendation) {
    public record Profile(String model, String purpose, int tasks, BigDecimal meanCostUsd,
                          BigDecimal meanCalls, BigDecimal meanSeconds) {}
    public record Pending(String purpose, int tasks, BigDecimal alreadySpent, int calls) {}
    public record Recommendation(int eligibleDays, BigDecimal suggestedDailyUsd, String reason) {}
    public record Forecast(BigDecimal spendUsd, BigDecimal utilizationPercent, int matchedTasks,
                           Long intervalSeconds, String reason) {}

    static BackgroundInsights load(JdbcTemplate db, LocalDate day, Instant now, ZoneId zone, HostSchedule schedule) {
        // Count a multi-step task once, against its first non-compaction chat model.
        // Include all of its settled costs, even if an earlier step ran before midnight.
        var profiles = db.query("""
                WITH completed AS (
                    SELECT t.id, t.background_purpose AS purpose,
                        (array_agg(c.model ORDER BY c.started_at,c.id)
                          FILTER(WHERE c.operation='CHAT' AND coalesce(c.routing_reason,'') NOT LIKE 'COMPACTION%'))[1] AS model,
                        sum(c.cost_usd) AS cost, count(*) FILTER(WHERE c.operation='CHAT' AND c.state='SETTLED') AS calls,
                        t.prior_run_ms/1000.0 + extract(epoch FROM t.finished_at-t.started_at) AS seconds
                    FROM tasks t JOIN llm_budget_calls c ON c.task_id=t.id AND c.workload='BACKGROUND'
                    WHERE t.source='BACKGROUND' AND t.status='SUCCEEDED' AND t.background_purpose IS NOT NULL
                        AND t.finished_at >= ? AND t.finished_at <= ? AND c.state <> 'REJECTED'
                    GROUP BY t.id HAVING bool_and(c.state='SETTLED')
                )
                SELECT model,purpose,count(*),round(avg(cost),10),round(avg(calls),3),round(avg(seconds),3)
                FROM completed WHERE model IS NOT NULL AND calls>0
                GROUP BY model,purpose ORDER BY model,purpose
                """, (rs, i) -> new Profile(rs.getString(1), rs.getString(2), rs.getInt(3),
                rs.getBigDecimal(4), rs.getBigDecimal(5), rs.getBigDecimal(6)),
                Timestamp.from(day.minusDays(6).atStartOfDay(zone).toInstant()), Timestamp.from(now));
        var pending = db.query("""
                SELECT coalesce(t.background_purpose,'GENERAL'),count(distinct t.id),coalesce(sum(c.cost_usd),0),
                       count(*) FILTER(WHERE c.operation='CHAT')
                FROM tasks t LEFT JOIN llm_budget_calls c
                    ON c.task_id=t.id AND c.workload='BACKGROUND' AND c.state='SETTLED'
                WHERE t.source='BACKGROUND' AND t.status IN ('QUEUED','RUNNING')
                    AND (t.resume_at IS NULL OR t.resume_at < ?)
                GROUP BY t.background_purpose ORDER BY t.background_purpose
                """, (rs, i) -> new Pending(rs.getString(1), rs.getInt(2), rs.getBigDecimal(3), rs.getInt(4)),
                Timestamp.from(day.plusDays(1).atStartOfDay(zone).toInstant()));
        int completed = db.queryForObject("""
                SELECT count(*) FROM tasks WHERE source='BACKGROUND' AND status='SUCCEEDED'
                    AND finished_at BETWEEN ? AND ?
                """, Integer.class, Timestamp.from(day.atStartOfDay(zone).toInstant()), Timestamp.from(now));
        var days = BudgetHistory.days(db, day.minusDays(7), day.minusDays(1), zone);
        return new BackgroundInsights(profiles, pending, completed, BudgetHistory.recommend(days, zone, schedule));
    }

    private Forecast unavailable(String reason) {
        return new Forecast(null, null, 0, null, reason);
    }

    /** Conditional on the current queue, rates, subscription pressure and remaining host hours. */
    Forecast forecast(BudgetStatus state) {
        var plan = state.backgroundPlan();
        if (!state.dualPlan()) return unavailable("нужны маршруты Astra и Sol");
        if (state.getBackgroundPause() != null || state.ownerBusy()) return unavailable("пауза");
        if (plan.remainingSeconds() == 0) return unavailable("рабочее время закончилось");
        if (pending.isEmpty()) return unavailable("нет задач до конца суток");
        var pace = state.subscription();
        if (pace == null || (!pace.ready() && pace.state() != SubscriptionPace.State.WAIT)) {
            return unavailable("ждём разрешения подписки");
        }
        BigDecimal cost = ZERO, calls = ZERO, seconds = ZERO;
        BigDecimal hold = ModelTariff.ASTRA.shortRequestReserve();
        int matched = 0;
        for (var item : pending) {
            var model = PlanRouting.tariff(Purpose.valueOf(item.purpose), state);
            if (state.backgroundAvailableUsd().compareTo(model.shortRequestReserve()) < 0
                    || model == ModelTariff.ASTRA && state.getRoutingMode() != PlanRouting.Mode.NORMAL) continue;
            var profile = profiles.stream().filter(p -> p.model.equals(model.route()) &&
                    p.purpose.equals(item.purpose) && p.tasks >= BackgroundPlan.MIN_SAMPLES).findFirst().orElse(null);
            if (profile == null) continue;
            var count = BigDecimal.valueOf(item.tasks);
            var remainingCost = profile.meanCostUsd.multiply(count).subtract(item.alreadySpent).max(ZERO);
            if (remainingCost.signum() == 0) continue;
            var remainingCalls = profile.meanCalls.multiply(count).subtract(BigDecimal.valueOf(item.calls)).max(BigDecimal.ONE);
            matched += item.tasks;
            cost = cost.add(remainingCost);
            calls = calls.add(remainingCalls);
            seconds = seconds.add(profile.meanSeconds.multiply(remainingCalls)
                    .divide(profile.meanCalls, 4, RoundingMode.HALF_UP));
            hold = hold.min(model.shortRequestReserve());
        }
        if (matched == 0) return unavailable("нужны 3 завершённые задачи этого типа на доступной модели");
        long interval = Math.max(pace.intervalSeconds(), Math.max(SubscriptionPacer.MIN_INTERVAL,
                seconds.divide(calls, 0, RoundingMode.CEILING).longValueExact()));
        if (plan.intervalSeconds() != null) interval = Math.max(interval, plan.intervalSeconds());
        Instant first = state.nextBackgroundAt();
        if (pace.retryAt() != null && first.isBefore(pace.retryAt())) first = pace.retryAt();
        Instant start = state.hostWindow().accepts(state.evaluatedAt()) ? state.evaluatedAt() : state.nextHostStart();
        long remaining = Math.max(0, plan.remainingSeconds() - Math.max(0, Duration.between(start, first).getSeconds()));
        var callCost = cost.divide(calls, 10, RoundingMode.HALF_UP);
        var capacity = callCost.multiply(BigDecimal.valueOf(Math.ceilDiv(remaining, interval)));
        var cash = state.backgroundAvailableUsd().subtract(hold).add(callCost).max(ZERO);
        var gap = plan.targetUsd().subtract(state.backgroundCommittedUsd()).max(ZERO);
        var extra = cost.min(capacity).min(cash).min(gap).min(state.backgroundAvailableUsd());
        String reason = extra.compareTo(gap) == 0 ? "цель" : extra.compareTo(cost) == 0 ? "объём очереди"
                : extra.compareTo(cash) == 0 ? "резерв вызова"
                : interval == pace.intervalSeconds() ? "темп подписки" : "темп работы";
        var forecast = plan.usage().spentUsd().add(extra);
        return new Forecast(forecast, BackgroundPlan.percent(forecast, plan.usage().quotaUsd()), matched, interval, reason);
    }

    String describe(BudgetStatus state) {
        int count = pending.stream().mapToInt(Pending::tasks).sum();
        var out = new StringBuilder("Задач в работе и очереди до конца суток · ").append(count)
                .append(" · завершено сегодня ").append(completedToday);
        var f = forecast(state);
        if (f.spendUsd == null) out.append("\nПрогноз · ").append(f.reason);
        else out.append("\nПрогноз по ").append(f.matchedTasks).append(" из ").append(count).append(" задач · $")
                .append(number(f.spendUsd.setScale(4, RoundingMode.HALF_UP))).append(" · ")
                .append(number(f.utilizationPercent)).append("%\nИнтервал в прогнозе · ").append(f.intervalSeconds)
                .append(" с · ").append(f.reason);
        if (state.dualPlan()) {
            out.append("\nРекомендация на завтра · ");
            if (recommendation.suggestedDailyUsd != null) out.append("$").append(number(recommendation.suggestedDailyUsd))
                    .append(" в сутки · ");
            out.append(recommendation.reason).append(" · учтено ").append(recommendation.eligibleDays).append(" из 7");
        }
        if (!profiles.isEmpty()) out.append("\n\nЗа 7 дней · в среднем на фоновую задачу");
        for (var p : profiles) {
            out.append("\n").append(ModelTariff.displayName(p.model)).append(" · ").append(CostReport.taskName(p.purpose))
                    .append(" × ").append(p.tasks).append(" · $").append(number(p.meanCostUsd))
                    .append(" · ").append(number(p.meanSeconds)).append(" с · вызовов ").append(number(p.meanCalls));
        }
        return out.toString();
    }
}
