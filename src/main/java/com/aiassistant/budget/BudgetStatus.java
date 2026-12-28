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
        HostSchedule.Window hostWindow, Instant nextHostStart, boolean dualPlan, boolean liveHold,
        BackgroundPlan backgroundPlan, BackgroundInsights insights) {

    static final BigDecimal OWNER_SHARE = new BigDecimal("0.15");
    private static final BigDecimal EXTRA_SHARE = new BigDecimal("0.30");

    public enum PauseReason { BELOW_3_PERCENT, SOL_RESERVE, ACTIVE_HOLD, TARIFF_OVERRUN }

    public record BackgroundPause(PauseReason reason, Instant recheckAt, String text) {}

    static BigDecimal baseReserve(BigDecimal limit, BigDecimal ownerUsed, boolean dual) {
        return limit.multiply(OWNER_SHARE).subtract(ownerUsed)
                .max(dual ? ModelTariff.ASTRA.shortRequestReserve() : ZERO);
    }

    // Routing thresholds and cash admission are independent. In particular SOL_ONLY
    // is still the correct routing mode when even the cheapest hold no longer fits.
    public BackgroundPause getBackgroundPause() {
        if (blocked) return new BackgroundPause(PauseReason.TARIFF_OVERRUN, resetsAt,
                "Вызовы приостановлены. Проверьте тарифы.");
        boolean stopped = getRoutingMode() == PlanRouting.Mode.STOP;
        BigDecimal needed = ModelTariff.SOL.shortRequestReserve();
        if (!stopped && (!dualPlan || backgroundAvailableUsd.compareTo(needed) >= 0)) return null;
        if (liveHold) {
            return new BackgroundPause(PauseReason.ACTIVE_HOLD, null,
                    "Фон ждёт расчёта текущих вызовов. Часть бюджета временно занята.");
        }
        Instant check = extraOwnerReserveUsd.signum() > 0 && extraReserveUntil.isBefore(resetsAt)
                ? extraReserveUntil : resetsAt;
        String reason = stopped ? "Осталось менее 3% фоновой квоты."
                : "Недостаточно резерва для Sol. Доступно " + usd(backgroundAvailableUsd)
                    + ", требуется " + usd(needed) + ".";
        return new BackgroundPause(stopped ? PauseReason.BELOW_3_PERCENT : PauseReason.SOL_RESERVE, check,
                "Фоновая работа приостановлена. " + reason + "\nПересчёт бюджета " + time(check) + " · " + zone);
    }

    private String backgroundState() {
        var pause = getBackgroundPause();
        if (pause != null) return "\n" + pause.text();
        return getRoutingMode() == PlanRouting.Mode.SOL_ONLY ? " · только Sol" : " · выбор по задаче";
    }

    public String getText() {
        return "Бюджет на " + day + " · " + zone + " · в ценах API\n"
                + "Потрачено " + usd(spentUsd) + " из " + usd(limitUsd)
                + "\nВ работе " + usd(heldUsd) + " · без подтверждения " + usd(unknownUsd)
                + "\nДоступно " + usd(availableUsd) + ", из них для владельца сохранено " + usd(ownerReserveUsd)
                + (extraReserveUntil == null ? "" : "\nВ том числе вне расписания " + usd(extraOwnerReserveUsd)
                        + " до " + time(extraReserveUntil))
                + (dualPlan ? "\nРезерв одного вызова Astra · " + usd(ModelTariff.ASTRA.shortRequestReserve())
                        + (availableUsd.compareTo(ModelTariff.ASTRA.shortRequestReserve()) < 0
                                ? " · сейчас не хватает" : " · обеспечен") : "")
                + "\nФону доступно до " + usd(backgroundAvailableUsd)
                + "\nОстаток фоновой квоты " + getBackgroundPercent().toPlainString() + "%" + backgroundState()
                + "\nОбновление в " + resetsAt.atZone(ZoneId.of(zone)).toLocalTime()
                + "\nФон по расписанию · " + time(hostWindow.opens()) + " — " + time(hostWindow.cutoff())
                + (hostWindow.accepts(evaluatedAt) ? "" : "\nПауза по расписанию до " + time(nextHostStart))
                + (ownerBusy ? "\nФон на паузе, есть поручение владельца." : "")
                + "\n\n" + backgroundPlan.describe()
                + (insights == null ? "" : "\n" + insights.describe(this))
                + (subscription == null ? "" : "\n\n" + subscription.describe()
                        + "\nФон Astra · " + planDecision(ModelTariff.ASTRA)
                        + "\nФон Sol · " + planDecision(ModelTariff.SOL));
    }

    public BackgroundInsights.Forecast getForecast() {
        return insights == null ? null : insights.forecast(this);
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

    public String planSummary(Purpose purpose) {
        var tariff = PlanRouting.tariff(purpose, this);
        return isPlanAllowed(tariff) ? (tariff == ModelTariff.ASTRA ? "Astra" : "Sol") : planDecision(tariff);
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
        if (blocked) return "проверьте тарифы";
        if (getBackgroundPause() != null) return "пауза";
        if (tariff == ModelTariff.ASTRA && getRoutingMode() == PlanRouting.Mode.SOL_ONLY) return "остаток ниже 10%";
        if (!hostWindow.accepts(evaluatedAt)) return "вне рабочего интервала";
        if (ownerBusy) return "приоритет владельца";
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
                new HostSchedule(zone.getId(), "00:00", "00:00", Duration.ZERO), false, held.signum() > 0,
                BackgroundPlan.Sample.empty(background), null);
    }

    static BudgetStatus calculate(LocalDate day, ZoneId zone, BigDecimal limit, BigDecimal spent,
            BigDecimal held, BigDecimal unknown, BigDecimal background, boolean blocked,
            OwnerActivity.Status activity, BigDecimal committedBefore, BigDecimal ownerBefore,
            BigDecimal pendingBackground, Instant now, SubscriptionPace subscription, HostSchedule schedule,
            boolean dualPlan, boolean liveHold, BackgroundPlan.Sample sample, BackgroundInsights insights) {
        Instant start = day.atStartOfDay(zone).toInstant();
        Instant reset = day.plusDays(1).atStartOfDay(zone).toInstant();
        BigDecimal committed = spent.add(held).add(unknown);
        BigDecimal ownerUsed = committed.subtract(background);
        BigDecimal free = blocked ? ZERO : limit.subtract(committed).max(ZERO);
        // A small owner request must not let background work eat into the next Astra hold.
        BigDecimal protectedNow = baseReserve(limit, ownerUsed, dualPlan);
        BigDecimal reserve = protectedNow.min(free);
        BigDecimal extra = ZERO;
        if (activity.extraSince() != null) {
            // Freeze the baseline at the first unexpected request. Subsequent background
            // spending cannot erode it, and owner spending above the base consumes it.
            BigDecimal protectedBefore = baseReserve(limit, ownerBefore, dualPlan);
            BigDecimal beforeFree = limit.subtract(committedBefore).subtract(protectedBefore);
            BigDecimal consumed = ownerUsed.add(protectedNow).subtract(ownerBefore).subtract(protectedBefore).max(ZERO);
            extra = beforeFree.multiply(EXTRA_SHARE).subtract(consumed).max(ZERO).min(free.subtract(reserve));
            reserve = reserve.add(extra);
        }
        BigDecimal backgroundFree = free.subtract(reserve).max(ZERO);
        var plan = BackgroundPlan.calculate(start, reset, now, schedule, backgroundFree, background, sample, dualPlan);
        return new BudgetStatus(day, zone.getId(), reset, limit, spent, held, unknown, free, reserve,
                backgroundFree, plan.targetUsd(), background, plan.nextStart(), blocked, extra, activity.extraUntil(), activity.busy(),
                pendingBackground, now, subscription, schedule.currentOrNext(now), schedule.nextStart(now), dualPlan, liveHold,
                plan, insights);
    }
}
