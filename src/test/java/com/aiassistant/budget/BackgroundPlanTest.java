package com.aiassistant.budget;

import com.aiassistant.host.HostSchedule;
import com.aiassistant.contracts.llm.TokenUsage;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

import static java.math.BigDecimal.ZERO;
import static org.assertj.core.api.Assertions.assertThat;

class BackgroundPlanTest {
    private static final ZoneId ZONE = ZoneId.of("Asia/Tomsk");
    private static final Instant START = LocalDate.of(2026, 12, 26).atStartOfDay(ZONE).toInstant();
    private static final Instant END = START.plusSeconds(86400);
    private static final HostSchedule HOURS = new HostSchedule(ZONE.getId(), "10:00", "00:00", Duration.ofMinutes(30));
    private static final BigDecimal QUOTA = new BigDecimal("27.16");

    private BackgroundPlan plan(Instant now, Instant last, String cost, long calls) {
        var spent = new BigDecimal(cost);
        return BackgroundPlan.calculate(START, END, now, HOURS, QUOTA.subtract(spent), spent,
                new BackgroundPlan.Sample(spent, calls, spent, last, null), true);
    }

    @Test
    void respondsToProgressWithoutMovingTheDeadlineOnEachRead() {
        var mid = START.plusSeconds(16 * 3600 + 2700);
        var steady = plan(mid, mid, "12", 300);
        assertThat(steady.expectedPercent()).isEqualByComparingTo("45");
        assertThat(steady.targetUsd()).isEqualByComparingTo("24.444");
        assertThat(steady.mode()).isEqualTo(BackgroundPlan.Mode.STEADY);
        assertThat(steady.intervalSeconds()).isEqualTo(79);
        assertThat(steady.nextStart()).isEqualTo(mid.plusSeconds(79));
        assertThat(plan(mid.plusSeconds(60), mid, "12", 300).nextStart()).isEqualTo(steady.nextStart());
        var early = START.plusSeconds(13 * 3600);
        var ahead = plan(early, early, "12", 300);
        assertThat(ahead.mode()).isEqualTo(BackgroundPlan.Mode.SLOW_DOWN);
        assertThat(ahead.intervalSeconds()).isGreaterThan(steady.intervalSeconds());
        var late = START.plusSeconds(21 * 3600);
        var behind = plan(late, late, "12", 300);
        assertThat(behind.mode()).isEqualTo(BackgroundPlan.Mode.CATCH_UP);
        assertThat(behind.intervalSeconds()).isEqualTo(30);
        assertThat(plan(late, late, "24.45", 600).nextStart()).isEqualTo(END.plusSeconds(36000));
        assertThat(plan(END.minusSeconds(600), late, "12", 300).mode()).isEqualTo(BackgroundPlan.Mode.CLOSED);
        assertThat(plan(late, late, "0.12", 2).mode()).isEqualTo(BackgroundPlan.Mode.LEARNING);
    }

    @Test
    void budgetsEnoughTimeForTheSolOnlyTailOfAMixedQueue() {
        var sol = new BigDecimal("0.03");
        var average = new BigDecimal("0.048");
        var history = new BackgroundPlan.Sample(ZERO, 24, average.multiply(BigDecimal.valueOf(24)), START, sol);
        // $19.32 / .048 in mixed mode, then $5.124 / .03 once the Astra hold no longer fits.
        assertThat(history.expectedCalls(QUOTA, QUOTA, new BigDecimal("24.444"), average))
                .isEqualByComparingTo("573.3");
        assertThat(history.expectedCalls(new BigDecimal("6"), QUOTA, new BigDecimal("3"), average))
                .isEqualByComparingTo("100");
        assertThat(history.expectedCalls(new BigDecimal("9"), new BigDecimal("100"), new BigDecimal("6"), average))
                .isEqualByComparingTo("200");
    }

    @Test
    void steadyApprovedTasksReachTargetWhenThroughputAllowsAndNeverForceAnExpensiveCall() {
        var normal = replay(60, new TokenUsage(10000, 1000));
        assertThat(normal).isBetween(new BigDecimal("85"), new BigDecimal("91"));
        assertThat(replay(30, new TokenUsage(10000, 1000, 5000, 0)))
                .isBetween(new BigDecimal("85"), new BigDecimal("91"));
        assertThat(replay(60, new TokenUsage(4000, 500))).isLessThan(new BigDecimal("40"));
        assertThat(replay(90, new TokenUsage(10000, 1000))).isLessThan(normal);
    }

    private BigDecimal replay(int spacing, TokenUsage usage) {
        Instant now = START.plusSeconds(36000), last = null;
        BigDecimal spent = ZERO;
        long calls = 0;
        while (now.isBefore(END)) {
            var next = plan(now, last, spent.toPlainString(), calls).nextStart();
            if (next.isAfter(now)) now = next;
            if (!now.isBefore(END) || !HOURS.currentOrNext(now).accepts(now)
                    || QUOTA.subtract(spent).compareTo(ModelTariff.SOL.shortRequestReserve()) < 0) break;
            spent = spent.add(ModelTariff.SOL.cost(usage));
            calls++;
            last = now;
            now = now.plusSeconds(spacing);
        }
        return BackgroundPlan.percent(spent, QUOTA);
    }

    @Test
    void zeroQuotaHasNoUtilizationAndUnconfirmedMoneyIsNeverReportedAsWork() {
        assertThat(BackgroundPlan.Usage.of(ZERO, ZERO, ZERO).usedPercent()).isNull();
        var usage = BackgroundPlan.Usage.of(new BigDecimal("20"), new BigDecimal("5"), new BigDecimal("9"));
        assertThat(usage.usedPercent()).isEqualByComparingTo("25");
        assertThat(usage.unconfirmedUsd()).isEqualByComparingTo("4");
    }
}
