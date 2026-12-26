package com.aiassistant.budget;

import com.aiassistant.host.HostSchedule;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import static java.math.BigDecimal.ZERO;

/** Read-only, settled day comparisons. Do not mix the owner's temporary session with the final daily quota. */
final class BudgetHistory {
    private BudgetHistory() {}

    record Day(LocalDate day, BigDecimal limit, BigDecimal owner, BigDecimal spent, BigDecimal committed,
               boolean dual, boolean incomplete, int productiveSlots, boolean failed) {
        BackgroundPlan.Usage usage() {
            var protectedUsd = BudgetStatus.baseReserve(limit, owner, dual);
            var quota = limit.subtract(owner).subtract(protectedUsd).max(committed);
            return BackgroundPlan.Usage.of(quota, spent, committed);
        }
    }

    static List<Day> days(JdbcTemplate db, LocalDate first, LocalDate last, ZoneId zone) {
        return db.query("""
                SELECT d.budget_day,d.limit_usd,
                    coalesce(sum(coalesce(c.cost_usd,c.maximum_usd)) FILTER(WHERE c.workload='OWNER'),0) AS owner_usd,
                    coalesce(sum(c.cost_usd) FILTER(WHERE c.workload='BACKGROUND' AND c.state='SETTLED'),0) AS spent,
                    coalesce(sum(coalesce(c.cost_usd,c.maximum_usd)) FILTER(WHERE c.workload='BACKGROUND'),0) AS committed,
                    bool_or(c.routing_reason IS NOT NULL) AS dual,
                    bool_or(c.state IN ('UNKNOWN','HELD') OR c.cost_usd>c.maximum_usd) AS incomplete,
                    (SELECT count(*) FROM background_observations s WHERE s.budget_day=d.budget_day
                        AND s.healthy AND s.demand AND NOT s.owner_busy) AS slots,
                    EXISTS (SELECT 1 FROM tasks t WHERE t.source='BACKGROUND' AND t.status='FAILED'
                        AND (t.finished_at AT TIME ZONE ?)::date=d.budget_day) AS failed
                FROM llm_budget_days d LEFT JOIN llm_budget_calls c USING (budget_day)
                WHERE d.budget_day BETWEEN ? AND ? GROUP BY d.budget_day
                """, (rs, i) -> new Day(rs.getObject("budget_day", LocalDate.class), rs.getBigDecimal("limit_usd"),
                rs.getBigDecimal("owner_usd"), rs.getBigDecimal("spent"), rs.getBigDecimal("committed"),
                rs.getBoolean("dual"), rs.getBoolean("incomplete"), rs.getInt("slots"), rs.getBoolean("failed")),
                zone.getId(), first, last);
    }

    static BackgroundInsights.Recommendation recommend(List<Day> days, ZoneId zone, HostSchedule schedule) {
        List<BigDecimal> estimates = new ArrayList<>();
        for (var d : days) {
            long working = schedule.workingMillis(d.day.atStartOfDay(zone).toInstant(),
                    d.day.plusDays(1).atStartOfDay(zone).toInstant());
            // Only sustained demand on an available host counts. Missing slots are never inferred.
            if (!d.dual || d.failed || d.incomplete || d.spent.signum() <= 0 || working == 0
                    || d.productiveSlots * BackgroundSampler.SLOT_SECONDS * 1000L * 5 < working * 4) continue;
            var used = d.usage().usedPercent();
            if (used.compareTo(BigDecimal.valueOf(85)) >= 0 && used.compareTo(BigDecimal.valueOf(98)) <= 0) {
                estimates.add(d.limit);
                continue;
            }
            var need = d.spent.divide(BackgroundPlan.TARGET, 8, RoundingMode.CEILING);
            // Invert the two constraints on background quota. Larger limits can be governed by the 15% rule.
            estimates.add(need.add(d.owner).add(ModelTariff.ASTRA.shortRequestReserve())
                    .max(need.divide(BigDecimal.ONE.subtract(BudgetStatus.OWNER_SHARE), 8, RoundingMode.CEILING)));
        }
        int count = estimates.size();
        if (count < 3) return new BackgroundInsights.Recommendation(count, null, "нужно 3 полных дня с нагрузкой");
        estimates.sort(BigDecimal::compareTo);
        var median = estimates.get((count - 1) / 2).add(estimates.get(count / 2))
                .divide(BigDecimal.valueOf(2), 2, RoundingMode.CEILING);
        // Under a small quota even a day of tiny calls can stop below 85% at the Sol hold.
        if (median.subtract(ModelTariff.ASTRA.shortRequestReserve()).multiply(new BigDecimal("0.15"))
                .compareTo(ModelTariff.SOL.shortRequestReserve()) < 0) {
            return new BackgroundInsights.Recommendation(count, null, "малый бюджет может не оставить резерв Sol");
        }
        return new BackgroundInsights.Recommendation(count, median, "медиана по дням с нагрузкой");
    }
}
