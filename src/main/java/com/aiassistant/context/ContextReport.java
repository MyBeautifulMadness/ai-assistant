package com.aiassistant.context;

import com.aiassistant.contracts.memory.ContextBreakdown;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** One report for the HTTP API, CLI and Telegram. All numbers refer to past calls, never a new prompt. */
public record ContextReport(long number, String zone, LastCall last, Totals totals) {
    public enum CacheStatus { HIT, WRITE_ONLY, ZERO, PARTIAL, UNKNOWN }

    public record LastCall(Instant startedAt, String model, Long inputTokens, Long outputTokens, Long cachedTokens,
                           Long cacheWriteTokens, ContextBreakdown estimate) {
        /** A read is the only evidence of reuse. Do not infer backend support from an all-zero response. */
        public CacheStatus getCacheStatus() {
            if (cachedTokens != null && cachedTokens > 0) return CacheStatus.HIT;
            if (cachedTokens == null && cacheWriteTokens == null) return CacheStatus.UNKNOWN;
            if (cachedTokens == null || cacheWriteTokens == null) return CacheStatus.PARTIAL;
            return cacheWriteTokens > 0 ? CacheStatus.WRITE_ONLY : CacheStatus.ZERO;
        }
    }

    public record Totals(long calls, long measuredCalls, long inputTokens, long outputTokens,
                         long compactionCalls, long cacheReportedCalls, long cacheInputTokens, long cachedTokens,
                         long cacheHitCalls, long cacheWriteReportedCalls, long cacheWriteTokens,
                         long cacheCostCalls, BigDecimal cacheSavingsUsd) {
        public BigDecimal getCacheHitPercent() {
            if (cacheInputTokens == 0) return null;
            return BigDecimal.valueOf(cachedTokens).movePointRight(2)
                    .divide(BigDecimal.valueOf(cacheInputTokens), 2, RoundingMode.HALF_UP).stripTrailingZeros();
        }
    }

    public String getText() {
        var text = new StringBuilder("Контекст · диалог №").append(number);
        if (totals.calls() == 0) {
            return text + "\nВ этом диалоге пока нет замеров. Они появятся после ответа модели.";
        }
        if (last != null) {
            String time = DateTimeFormatter.ofPattern("dd.MM HH:mm:ss").withZone(ZoneId.of(zone)).format(last.startedAt());
            text.append("\nПоследний запрос · ").append(last.model()).append(" · ").append(time);
            if (last.inputTokens() == null) {
                text.append("\nМодель не сообщила расход токенов.");
            } else {
                text.append("\nПо данным модели · вход ").append(n(last.inputTokens()));
                if (last.cachedTokens() != null) text.append(" (из кэша ").append(n(last.cachedTokens())).append(")");
                text.append(" · выход ").append(n(last.outputTokens()));
                switch (last.getCacheStatus()) {
                    case HIT -> {
                        text.append("\nКэш · есть попадание");
                        if (last.cacheWriteTokens() != null) text.append(" · запись ").append(n(last.cacheWriteTokens()));
                    }
                    case WRITE_ONLY -> text.append("\nКэш · записано ").append(n(last.cacheWriteTokens()))
                            .append(" токенов, попадания нет");
                    case ZERO -> text.append("\nКэш · по данным шлюза прочитано 0, записано 0");
                    case PARTIAL -> text.append(last.cachedTokens() == null
                            ? "\nКэш · чтение неизвестно · запись " + n(last.cacheWriteTokens())
                            : "\nКэш · попадания нет, запись неизвестна");
                    case UNKNOWN -> text.append("\nКэш · шлюз не передал счётчики");
                }
            }
            if (last.estimate() != null) {
                appendEstimate(text, last.estimate());
            } else {
                text.append("\nДля этого запроса разбивка контекста не сохранена.");
            }
        }
        text.append("\n\nЗа диалог · вызовов ").append(totals.calls())
                .append(", из них на сжатие ").append(totals.compactionCalls());
        if (totals.measuredCalls() > 0) {
            text.append("\nВсего токенов · вход ").append(n(totals.inputTokens()))
                    .append(" · выход ").append(n(totals.outputTokens()));
        }
        if (totals.measuredCalls() < totals.calls()) {
            text.append("\nБез статистики токенов · ").append(totals.calls() - totals.measuredCalls());
        }
        var hit = totals.getCacheHitPercent();
        if (hit == null) {
            text.append("\nДоля входа из кэша · нет данных");
        } else {
            text.append("\nИз кэша · ").append(n(totals.cachedTokens())).append(" из ")
                    .append(n(totals.cacheInputTokens())).append(" входных токенов (")
                    .append(hit.toPlainString().replace('.', ',')).append("%)");
            text.append("\nВызовы с попаданием · ").append(totals.cacheHitCalls()).append(" из ")
                    .append(totals.cacheReportedCalls());
            if (totals.cacheReportedCalls() < totals.calls()) {
                text.append("\nДанные кэша для ").append(totals.cacheReportedCalls()).append(" из ")
                        .append(totals.calls()).append(" вызовов");
            }
        }
        if (totals.cacheWriteReportedCalls() > 0) {
            text.append("\nЗапись в кэш · ").append(n(totals.cacheWriteTokens())).append(" токенов (замеры ")
                    .append(totals.cacheWriteReportedCalls()).append("/").append(totals.calls()).append(")");
        } else {
            text.append("\nЗапись в кэш · нет данных");
        }
        var savings = totals.cacheSavingsUsd();
        if (savings != null) {
            text.append("\nПо тарифам API · ").append(savings.signum() < 0 ? "доп. расход" : "экономия")
                    .append(" $").append(savings.abs().stripTrailingZeros().toPlainString())
                    .append(" (замеры ").append(totals.cacheCostCalls()).append("/").append(totals.calls()).append(")");
        }
        return text.toString();
    }

    private static void appendEstimate(StringBuilder text, ContextBreakdown b) {
        int percent = (int) (100L * b.guardedInput() / b.inputLimit());
        int filled = percent / 5;
        text.append("\n\nОкно приложения · ").append(n(b.windowTokens()))
                .append(" · на ответ ").append(n(b.reservedOutputTokens()));
        var correction = b.calibration();
        if (correction != null) {
            text.append("\nJTokkit · ").append(n(b.rawInput()));
            if (correction.profile() == null) {
                text.append(" × ").append(BigDecimal.valueOf(correction.permille(), 3).toPlainString().replace('.', ','));
            } else {
                int offset = b.estimatedInput() - b.rawInput();
                text.append(" · поправка ").append(offset > 0 ? "+" : "").append(n(offset));
            }
            text.append(" · замеров ").append(correction.samples())
                    .append("\nОценка входа · ").append(n(b.estimatedInput()))
                    .append("\nС запасом ").append(correction.marginPercent()).append("% · ");
        } else {
            text.append("\nОценка входа по байтам · ");
        }
        text.append(n(b.guardedInput())).append(" из ").append(n(b.inputLimit()))
                .append("\n").append("█".repeat(filled)).append("░".repeat(20 - filled)).append(" ").append(percent).append("%")
                .append("\nПорог сжатия · ").append(n(b.thresholdTokens())).append(" (").append(b.thresholdPercent()).append("%)")
                .append(correction == null ? "\n\nРазбивка оценки в токенах" : "\n\nРазбивка JTokkit до поправки")
                .append("\nИнструкции и навыки · ").append(n(b.instructions()))
                .append("\nОписания инструментов · ").append(n(b.toolDefinitions()))
                .append("\nИстория и поручение · ").append(n(b.history()))
                .append("\nРезультаты инструментов · ").append(n(b.toolResults()))
                .append("\nФакты из памяти · ").append(n(b.memory()))
                .append("\nРезюме истории · ").append(n(b.summary()))
                .append("\nСлужебные данные · ").append(n(b.framing()));
        var selection = b.selection();
        if (selection != null && selection.available() > 0) {
            long loaded = selection.sent().stream().filter(name -> !RequestTools.NAME.equals(name)).count();
            text.append("\n\nВыбрано инструментов · ").append(loaded).append(" из ").append(selection.available());
            if (!selection.enabled()) text.append(" (отбор выключен)");
            if (!selection.sent().isEmpty()) {
                text.append("\nПереданы схемы · ").append(String.join(", ", selection.sent().stream().limit(8).toList()));
                if (selection.sent().size() > 8) text.append(" и ещё ").append(selection.sent().size() - 8);
            }
            if (b.savedToolDefinitionTokens() > 0) {
                text.append("\nОценка описаний · ").append(n(selection.fullDefinitionTokens()))
                        .append(" → ").append(n(b.toolDefinitions())).append(" (−")
                        .append(100L * b.savedToolDefinitionTokens() / selection.fullDefinitionTokens()).append("%)");
            }
        }
        if (b.limitedResults() > 0) {
            text.append("\n\nСокращено результатов · ").append(b.limitedResults())
                    .append("\nОбъём всех результатов · ").append(n(b.originalToolResults())).append(" → ").append(n(b.toolResults()))
                    .append(b.savedToolResultTokens() >= 0 ? "\nОсвобождено по оценке · " : "\nДополнительно по оценке · ")
                    .append(n(Math.abs(b.savedToolResultTokens()))).append(" токенов (")
                    .append(100L * Math.abs(b.savedToolResultTokens()) / b.originalToolResults()).append("%)");
        }
        if (b.compactionRounds() > 0) {
            text.append("\nСжатий перед запросом · ").append(b.compactionRounds())
                    .append("\nОценка до и после сжатия · ").append(n(b.initialInput())).append(" → ").append(n(b.estimatedInput()));
        }
    }

    private static String n(long value) {
        return String.format(Locale.ROOT, "%,d", value).replace(',', ' ');
    }
}
