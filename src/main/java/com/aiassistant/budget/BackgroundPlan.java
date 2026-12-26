package com.aiassistant.budget;

import com.aiassistant.host.HostSchedule;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;

import static java.math.BigDecimal.ZERO;

/** The confirmed bill measures utilization. Holds count only when admitting more work. */
public record BackgroundPlan(Usage usage, BigDecimal targetUsd, BigDecimal expectedPercent,
        long remainingSeconds, long samples, BigDecimal meanCallUsd, Long intervalSeconds,
        Instant nextStart, Mode mode) {
    static final BigDecimal TARGET = new BigDecimal("0.90");
    static final int MIN_SAMPLES = 3;
    public enum Mode { LEARNING, CATCH_UP, STEADY, SLOW_DOWN, TARGET_REACHED, CLOSED }

    public record Usage(BigDecimal quotaUsd, BigDecimal spentUsd, BigDecimal unconfirmedUsd,
                        BigDecimal usedPercent) {
        static Usage of(BigDecimal quota, BigDecimal spent, BigDecimal committed) {
            return new Usage(quota, spent, committed.subtract(spent), percent(spent, quota));
        }

        String describe() {
            return "Утилизация фона · $" + number(spentUsd) + " из $" + number(quotaUsd)
                    + (usedPercent == null ? " · нет квоты" : " · " + number(usedPercent) + "%")
                    + (unconfirmedUsd.signum() > 0 ? "\nНе включено в расход · $" + number(unconfirmedUsd) : "");
        }
    }

    record Sample(BigDecimal spent, long calls, BigDecimal chatCost, Instant lastStart, BigDecimal solMeanUsd) {
        static Sample empty(BigDecimal spent) { return new Sample(spent, 0, ZERO, null, null); }

        BigDecimal expectedCalls(BigDecimal free, BigDecimal quota, BigDecimal gap, BigDecimal average) {
            // After the Astra hold or the 10% gate, the same dollars need more Sol calls.
            var boundary = ModelTariff.ASTRA.shortRequestReserve().max(quota.movePointLeft(1));
            var mixed = free.subtract(boundary).max(ZERO).min(gap);
            var solPrice = solMeanUsd == null || solMeanUsd.signum() <= 0 ? average : solMeanUsd;
            return mixed.divide(average, 10, RoundingMode.CEILING)
                    .add(gap.subtract(mixed).divide(solPrice, 10, RoundingMode.CEILING));
        }
    }

    static BackgroundPlan calculate(Instant start, Instant reset, Instant now, HostSchedule schedule,
            BigDecimal free, BigDecimal committed, Sample sample, boolean dual) {
        var quota = committed.add(free);
        var usage = Usage.of(quota, sample.spent(), committed);
        var target = quota.multiply(TARGET);
        var gap = target.subtract(committed);
        long total = schedule.workingMillis(start, reset);
        long left = schedule.workingMillis(now, reset);
        var expected = total == 0 ? ZERO : TARGET.movePointRight(2).multiply(BigDecimal.valueOf(total - left))
                .divide(BigDecimal.valueOf(total), 2, RoundingMode.HALF_UP);
        var average = sample.calls() == 0 ? null : sample.chatCost()
                .divide(BigDecimal.valueOf(sample.calls()), 10, RoundingMode.HALF_UP);
        Instant next = schedule.nextStart(reset);
        Long seconds = null;
        Mode mode = Mode.CLOSED;
        if (free.signum() > 0 && left > 0) {
            // Keep the original 95% curve as a hard upper pace, including during cold start.
            var ceiling = quota.multiply(new BigDecimal("0.95"));
            if (committed.compareTo(ceiling) < 0) {
                long millis = committed.multiply(BigDecimal.valueOf(total))
                        .divide(ceiling, 0, RoundingMode.CEILING).longValueExact();
                next = schedule.afterWork(start, reset, millis);
            }
            mode = Mode.LEARNING;
            if (dual && sample.calls() >= MIN_SAMPLES && average.signum() > 0) {
                if (gap.signum() <= 0) {
                    mode = Mode.TARGET_REACHED;
                    next = schedule.nextStart(reset);
                } else {
                    // Anchor at the last paid start. Polling /budget cannot move the deadline.
                    long span = schedule.workingMillis(sample.lastStart(), reset);
                    var calls = sample.expectedCalls(free, quota, gap, average);
                    seconds = BigDecimal.valueOf(span, 3).divide(calls, 0, RoundingMode.CEILING)
                            .min(BigDecimal.valueOf(86400)).longValueExact();
                    seconds = Math.max(SubscriptionPacer.MIN_INTERVAL, seconds);
                    Instant paced = schedule.afterWork(sample.lastStart(), reset, seconds * 1000);
                    if (paced.isAfter(next)) next = paced;
                    var delta = usage.usedPercent().subtract(expected);
                    mode = delta.abs().compareTo(BigDecimal.ONE) <= 0 ? Mode.STEADY
                            : delta.signum() < 0 ? Mode.CATCH_UP : Mode.SLOW_DOWN;
                }
            }
        }
        return new BackgroundPlan(usage, target, expected, left / 1000, sample.calls(), average, seconds, next, mode);
    }

    static BigDecimal percent(BigDecimal amount, BigDecimal total) {
        return total.signum() <= 0 ? null : amount.movePointRight(2).divide(total, 2, RoundingMode.HALF_UP);
    }

    static String number(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString().replace('.', ',');
    }

    String describe() {
        String result = usage.describe() + "\nЦель · 90% ($" + number(targetUsd.setScale(2, RoundingMode.HALF_UP))
                + ") · диапазон 85–98%";
        if (samples == 0) return result + "\nТемп · ждём первые фоновые вызовы";
        String pace = switch (mode) {
            case CLOSED -> "нет времени или квоты";
            case LEARNING -> "сбор статистики";
            case CATCH_UP -> "догоняем план";
            case SLOW_DOWN -> "опережаем план";
            case STEADY -> "по графику";
            case TARGET_REACHED -> "цель достигнута по занятым средствам";
        };
        return result + (intervalSeconds == null ? "\nТемп · " : "\nПо плану сейчас · " + number(expectedPercent) + "% · ") + pace
                + "\nЗа вызов в среднем · $" + number(meanCallUsd) + " · замеров " + samples
                + (intervalSeconds == null ? "" : "\nИнтервал по бюджету · " + intervalSeconds + " с");
    }
}
