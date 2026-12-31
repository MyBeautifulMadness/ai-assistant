package com.aiassistant.budget;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;

/** Daily API-equivalent spend across all channels. Only settled calls contribute to usage. */
public record CostReport(LocalDate day, String zone, CbrRateService.Rate rate, Budget budget,
                         BackgroundPlan.Usage backgroundUsage, Usage totals,
                         Map<String, Usage> byWorkload, Map<String, Usage> byTask, Map<String, Model> byModel) {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    public enum RateStatus { CONFIRMED, FALLBACK, UNAVAILABLE }

    public RateStatus getRateStatus() {
        if (rate == null) return RateStatus.UNAVAILABLE;
        return day.equals(rate.budgetDay()) ? RateStatus.CONFIRMED : RateStatus.FALLBACK;
    }

    public BigDecimal getRubPerUsd() {
        return rate == null ? null : rate.rubPerUsd();
    }

    public BigDecimal getLimitRub() {
        return budget == null || rate == null ? null : budget.limitUsd.multiply(rate.rubPerUsd());
    }

    public record Budget(BigDecimal limitUsd, BigDecimal spentUsd, BigDecimal usedPercent, BigDecimal heldUsd,
                         BigDecimal unknownUsd, BigDecimal availableUsd, BigDecimal ownerReserveUsd,
                         BigDecimal extraOwnerReserveUsd, BigDecimal backgroundAvailableUsd, boolean blocked,
                         BudgetStatus.BackgroundPause backgroundPause) {
        Budget(BudgetStatus s) {
            this(s.limitUsd(), s.spentUsd(), percent(s.spentUsd(), s.limitUsd()), s.heldUsd(), s.unknownUsd(),
                    s.availableUsd(), s.ownerReserveUsd(), s.extraOwnerReserveUsd(), s.backgroundAvailableUsd(), s.blocked(),
                    s.getBackgroundPause());
        }
    }

    public record Model(String name, Usage totals, Map<String, Usage> byWorkload, Map<String, Usage> byTask) {}

    public record Usage(long calls, long inputTokens, long outputTokens, BigDecimal costUsd, BigDecimal costRub,
                        long cacheReportedCalls, long cacheHitCalls, long cacheInputTokens, long cachedTokens) {
        static Usage empty(CbrRateService.Rate rate) {
            return new Usage(0, 0, 0, BigDecimal.ZERO, rate == null ? null : BigDecimal.ZERO, 0, 0, 0, 0);
        }

        Usage plus(Usage other) {
            return new Usage(calls + other.calls, inputTokens + other.inputTokens, outputTokens + other.outputTokens,
                    costUsd.add(other.costUsd), costRub == null ? null : costRub.add(other.costRub),
                    cacheReportedCalls + other.cacheReportedCalls,
                    cacheHitCalls + other.cacheHitCalls, cacheInputTokens + other.cacheInputTokens, cachedTokens + other.cachedTokens);
        }

        public long getTotalTokens() {
            return inputTokens + outputTokens;
        }

        // Compute both ratios from their own sums, never by averaging percentages across groups.
        public BigDecimal getCacheHitPercent() {
            return percent(BigDecimal.valueOf(cachedTokens), BigDecimal.valueOf(cacheInputTokens));
        }

        public BigDecimal getCacheHitCallPercent() {
            return percent(BigDecimal.valueOf(cacheHitCalls), BigDecimal.valueOf(cacheReportedCalls));
        }
    }

    public String getText() {
        var text = new StringBuilder("Расходы за ").append(day.format(DATE)).append(" · ").append(zone);
        if (rate == null) {
            text.append("\nКурс ЦБ РФ пока недоступен. Суммы только в долларах.");
        } else {
            var value = rate.rubPerUsd().stripTrailingZeros();
            text.append("\nКурс ЦБ РФ от ").append(rate.effectiveDate().format(DATE)).append(" · $1 = ")
                    .append(value.setScale(Math.max(4, value.scale())).toPlainString().replace('.', ',')).append(" ₽");
            if (getRateStatus() == RateStatus.FALLBACK) {
                text.append("\nСуммы в рублях примерные. Последний подтверждённый день — ")
                        .append(rate.budgetDay().format(DATE)).append(".");
            }
        }
        text.append("\n\nПо тарифам API потрачено ").append(money(totals));
        if (budget != null) {
            text.append("\nБюджет ").append(money(budget.limitUsd, getLimitRub()))
                    .append(" · использовано ").append(number(budget.usedPercent)).append("%")
                    .append("\nДоступно ").append(usd(budget.availableUsd))
                    .append(" · из них резерв владельца ").append(usd(budget.ownerReserveUsd));
            if (budget.extraOwnerReserveUsd.signum() > 0) {
                text.append("\nВ том числе вне расписания ").append(usd(budget.extraOwnerReserveUsd));
            }
            text.append("\nДоступно фону ").append(usd(budget.backgroundAvailableUsd))
                    .append("\nВ работе ").append(usd(budget.heldUsd))
                    .append(" · без подтверждения ").append(usd(budget.unknownUsd));
            if (budget.backgroundPause != null) text.append("\n").append(budget.backgroundPause.text());
        }
        if (backgroundUsage != null) text.append("\n").append(backgroundUsage.describe());
        if (totals.calls == 0) return text + "\n\nЗа этот день пока нет вызовов с подтверждённым расходом.";

        text.append("\n\nЗа сутки · вызовов ").append(n(totals.calls));
        appendTokens(text, totals);
        appendWorkloads(text, byWorkload);
        for (Model model : byModel.values()) {
            text.append("\n\nМодель · ").append(model.name).append(" · вызовов ").append(n(model.totals.calls))
                    .append("\n").append(money(model.totals));
            appendTokens(text, model.totals);
            appendWorkloads(text, model.byWorkload);
            if (model.byTask.size() == 1) {
                text.append("\nТип задачи · ").append(taskName(model.byTask.keySet().iterator().next()));
            } else {
                model.byTask.forEach((purpose, usage) -> appendTask(text, taskName(purpose), usage));
            }
        }
        // Show cross-model totals only where they differ from the per-model rows.
        byTask.forEach((purpose, usage) -> {
            if (byModel.values().stream().filter(m -> m.byTask.containsKey(purpose)).count() > 1) {
                appendTask(text, taskName(purpose) + " по всем моделям", usage);
            }
        });
        return text.toString();
    }

    private static void appendTokens(StringBuilder text, Usage u) {
        text.append("\nТокенов ").append(n(u.getTotalTokens())).append(" · вход ").append(n(u.inputTokens))
                .append(" · выход ").append(n(u.outputTokens));
        if (u.cacheReportedCalls == 0) {
            text.append("\nКэш · нет замеров");
            return;
        }
        text.append("\nИз кэша ").append(n(u.cachedTokens)).append(" из ").append(n(u.cacheInputTokens));
        if (u.cacheInputTokens > 0) text.append(" (").append(number(u.getCacheHitPercent())).append("%)");
        text.append("\nС попаданием ").append(n(u.cacheHitCalls)).append(" из ").append(n(u.cacheReportedCalls))
                .append(" замеров (").append(number(u.getCacheHitCallPercent())).append("%)");
    }

    private static void appendWorkloads(StringBuilder text, Map<String, Usage> split) {
        Usage owner = split.get("OWNER");
        Usage background = split.get("BACKGROUND");
        boolean mixed = owner.calls > 0 && background.calls > 0;
        text.append("\nВладелец · ").append(money(owner));
        if (mixed) appendTokens(text, owner);
        text.append("\nФон · ").append(money(background));
        if (mixed) appendTokens(text, background);
    }

    private static void appendTask(StringBuilder text, String label, Usage usage) {
        text.append("\n\n  • ").append(label).append(" · вызовов ").append(n(usage.calls))
                .append("\n").append(money(usage));
        appendTokens(text, usage);
    }

    static String taskName(String purpose) {
        return switch (purpose) {
            case "ARCHITECTURE" -> "Архитектура";
            case "REVIEW" -> "Ревью кода";
            case "COMPLEX_LOGIC" -> "Сложная логика";
            case "DIAGNOSIS" -> "Диагностика";
            case "PLAN_REVISION_ASTRA", "PLAN_REVISION_SOL" -> "Доработка плана";
            case "PLAN_REVIEW_ASTRA", "PLAN_REVIEW_SOL" -> "Ревью аналитики";
            case "ANALYSIS" -> "Анализ";
            case "BACKLOG" -> "Пополнение бэклога";
            case "DEVELOPMENT" -> "Разработка";
            case "EXTRACTION" -> "Извлечение фактов";
            case "GENERAL" -> "Общие вопросы";
            case "COMPACTION" -> "Сжатие истории";
            case "EMBED" -> "Эмбеддинги";
            default -> "Без классификации";
        };
    }

    private static BigDecimal percent(BigDecimal part, BigDecimal total) {
        return total.signum() == 0 ? null : part.movePointRight(2).divide(total, 2, RoundingMode.HALF_UP);
    }

    private static String money(Usage usage) {
        return money(usage.costUsd, usage.costRub);
    }

    private static String money(BigDecimal dollars, BigDecimal rubles) {
        if (rubles == null) return usd(dollars);
        BigDecimal rub = rubles.setScale(2, RoundingMode.HALF_UP);
        String amount = rub.signum() == 0 && rubles.signum() > 0 ? "<0,01" : number(rub);
        return usd(dollars) + " / " + amount + " ₽";
    }

    private static String usd(BigDecimal value) {
        return "$" + number(value);
    }

    private static String number(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString().replace('.', ',');
    }

    private static String n(long value) {
        return String.format(Locale.ROOT, "%,d", value).replace(',', ' ');
    }
}
