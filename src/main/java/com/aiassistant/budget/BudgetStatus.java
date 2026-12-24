package com.aiassistant.budget;

import com.aiassistant.contracts.llm.ChatRequest.Purpose;
import com.aiassistant.host.HostSchedule;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import static java.math.BigDecimal.ZERO;

public record BudgetStatus(LocalDate day, String zone, Instant resetsAt, BigDecimal limitUsd,
        BigDecimal spentUsd, BigDecimal heldUsd, BigDecimal unknownUsd, BigDecimal availableUsd,
        BigDecimal ownerReserveUsd, BigDecimal backgroundAvailableUsd, BigDecimal backgroundTargetUsd,
        BigDecimal backgroundCommittedUsd, Instant nextBackgroundAt, boolean blocked,
        BigDecimal extraOwnerReserveUsd, Instant extraReserveUntil, boolean ownerBusy,
        BigDecimal pendingBackgroundUsd, Instant evaluatedAt, SubscriptionPace subscription,
        HostSchedule.Window hostWindow, Instant nextHostStart) {

    private static final BigDecimal OWNER_SHARE = new BigDecimal("0.15");
    private static final BigDecimal TARGET_SHARE = new BigDecimal("0.95");
    private static final BigDecimal EXTRA_SHARE = new BigDecimal("0.30");

    public String getText() {
        return "Бюджет на " + day + " · " + zone + " · в ценах API\n"
                + "Потрачено " + usd(spentUsd) + " из " + usd(limitUsd)
                + "\nВ работе " + usd(heldUsd) + " · без подтверждения " + usd(unknownUsd)
                + "\nДоступно " + usd(availableUsd) + ", из них для владельца сохранено " + usd(ownerReserveUsd)
                + (extraReserveUntil == null ? "" : "\nВ том числе вне расписания " + usd(extraOwnerReserveUsd)
                        + " до " + time(extraReserveUntil))
                + "\nФону доступно до " + usd(backgroundAvailableUsd)
                + "\nОстаток фоновой квоты " + getBackgroundPercent().toPlainString() + "% · " + switch (getRoutingMode()) {
                    case NORMAL -> "выбор по задаче";
                    case SOL_ONLY -> "только Sol";
                    case STOP -> "фон остановлен, осталось менее 3%";
                }
                + "\nОбновление в " + resetsAt.atZone(ZoneId.of(zone)).toLocalTime()
                + "\nФон по расписанию · " + time(hostWindow.opens()) + " — " + time(hostWindow.cutoff())
                + (hostWindow.accepts(evaluatedAt) ? "" : "\nПауза по расписанию до " + time(nextHostStart))
                + (blocked ? "\nВызовы приостановлены. Проверьте тарифы." : "")
                + (ownerBusy ? "\nФон на паузе, есть поручение владельца." : "")
                + (subscription == null ? "" : "\n\n" + subscription.describe()
                        + "\nФон Astra · " + planDecision(ModelTariff.ASTRA)
                        + "\nФон Sol · " + planDecision(ModelTariff.SOL));
    }

    public PlanRouting.Mode getRoutingMode() {
        return PlanRouting.mode(backgroundAvailableUsd, backgroundCommittedUsd);
    }

    public BigDecimal getBackgroundPercent() {
        BigDecimal total = backgroundAvailableUsd.add(backgroundCommittedUsd);
        return total.signum() == 0 ? ZERO : backgroundAvailableUsd.movePointRight(2)
                .divide(total, 2, RoundingMode.DOWN).stripTrailingZeros();
    }

    public boolean allowsPlan(Purpose purpose) {
        return isPlanAllowed(PlanRouting.tariff(purpose, this));
    }

    public boolean isAstraBackgroundAllowed() {
        return isPlanAllowed(ModelTariff.ASTRA);
    }

    public boolean isSolBackgroundAllowed() {
        return isPlanAllowed(ModelTariff.SOL);
    }

    private boolean isPlanAllowed(ModelTariff tariff) {
        return hostWindow.accepts(evaluatedAt) && subscription != null && subscription.ready() && !ownerBusy && !blocked
                && getRoutingMode() != PlanRouting.Mode.STOP
                && (tariff == ModelTariff.SOL || getRoutingMode() == PlanRouting.Mode.NORMAL)
                && backgroundAvailableUsd.compareTo(tariff.shortRequestReserve()) >= 0
                && !evaluatedAt.isBefore(nextBackgroundAt);
    }

    private String planDecision(ModelTariff tariff) {
        if (getRoutingMode() == PlanRouting.Mode.STOP) return "остановлен";
        if (tariff == ModelTariff.ASTRA && getRoutingMode() == PlanRouting.Mode.SOL_ONLY) return "остаток ниже 10%";
        if (!hostWindow.accepts(evaluatedAt)) return "вне рабочего интервала";
        if (ownerBusy) return "приоритет владельца";
        if (blocked) return "проверьте тарифы";
        BigDecimal maximum = tariff.shortRequestReserve();
        if (backgroundAvailableUsd.compareTo(maximum) < 0) return "для вызова нужно " + usd(maximum);
        if (evaluatedAt.isBefore(nextBackgroundAt)) return "суточный график до " + time(nextBackgroundAt);
        return subscription.explanation(ZoneId.of(zone));
    }

    private String time(Instant instant) {
        return DateTimeFormatter.ofPattern("dd.MM HH:mm:ss").withZone(ZoneId.of(zone)).format(instant);
    }

    private static String usd(BigDecimal value) {
        return "$" + value.stripTrailingZeros().toPlainString();
    }

    static BudgetStatus calculate(LocalDate day, ZoneId zone, BigDecimal limit, BigDecimal spent,
            BigDecimal held, BigDecimal unknown, BigDecimal background, boolean blocked) {
        return calculate(day, zone, limit, spent, held, unknown, background, blocked,
                OwnerActivity.Status.INACTIVE, ZERO, ZERO, ZERO, day.atStartOfDay(zone).toInstant(), null,
                new HostSchedule(zone.getId(), "00:00", "00:00", Duration.ZERO));
    }

    static BudgetStatus calculate(LocalDate day, ZoneId zone, BigDecimal limit, BigDecimal spent,
            BigDecimal held, BigDecimal unknown, BigDecimal background, boolean blocked,
            OwnerActivity.Status activity, BigDecimal committedBefore, BigDecimal ownerBefore,
            BigDecimal pendingBackground, Instant now, SubscriptionPace subscription, HostSchedule schedule) {
        Instant start = day.atStartOfDay(zone).toInstant();
        Instant reset = day.plusDays(1).atStartOfDay(zone).toInstant();
        BigDecimal committed = spent.add(held).add(unknown);
        BigDecimal ownerUsed = committed.subtract(background);
        BigDecimal free = blocked ? ZERO : limit.subtract(committed).max(ZERO);
        BigDecimal base = limit.multiply(OWNER_SHARE);
        BigDecimal reserve = base.subtract(ownerUsed).max(ZERO).min(free);
        BigDecimal extra = ZERO;
        if (activity.extraSince() != null) {
            // Freeze the baseline at the first unexpected request. Subsequent background
            // spending cannot erode it, and owner spending above the base consumes it.
            BigDecimal beforeFree = limit.subtract(committedBefore).subtract(base.subtract(ownerBefore).max(ZERO));
            BigDecimal consumed = ownerUsed.subtract(ownerBefore.max(base)).max(ZERO);
            extra = beforeFree.multiply(EXTRA_SHARE).subtract(consumed).max(ZERO).min(free.subtract(reserve));
            reserve = reserve.add(extra);
        }
        BigDecimal backgroundFree = free.subtract(reserve).max(ZERO);
        BigDecimal target = background.add(backgroundFree).multiply(TARGET_SHARE);

        // Spread the target over the actual length of this local day. Work ahead of
        // schedule waits, unused time allows catch-up, and owner spending reduces the target.
        Instant next = schedule.nextStart(reset);
        if (background.compareTo(target) < 0 && backgroundFree.signum() > 0) {
            long millis = schedule.workingMillis(start, reset);
            long usedTime = background.multiply(BigDecimal.valueOf(millis))
                    .divide(target, 0, RoundingMode.CEILING).longValueExact();
            next = schedule.afterWork(start, reset, usedTime);
        }
        return new BudgetStatus(day, zone.getId(), reset, limit, spent, held, unknown, free, reserve,
                backgroundFree, target, background, next, blocked, extra, activity.extraUntil(), activity.busy(),
                pendingBackground, now, subscription, schedule.currentOrNext(now), schedule.nextStart(now));
    }
}
