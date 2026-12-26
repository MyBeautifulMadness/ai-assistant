package com.aiassistant.budget;

import com.aiassistant.budget.CostReport.Usage;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static java.math.BigDecimal.ZERO;
import static org.assertj.core.api.Assertions.assertThat;

class CostReportTest {
    @Test
    void weightsCacheHitsByMeasuredInputAndKeepsUnmeasuredCallsInSpend() {
        var first = new Usage(1, 100, 2, new BigDecimal("0.001"), new BigDecimal("0.09"), 1, 1, 100, 50);
        var miss = new Usage(1, 300, 3, new BigDecimal("0.003"), new BigDecimal("0.27"), 1, 0, 300, 0);
        var unknown = new Usage(1, 900, 4, new BigDecimal("0.009"), new BigDecimal("0.81"), 0, 0, 0, 0);
        assertThat(unknown.getCacheHitPercent()).isNull();
        assertThat(unknown.getCacheHitCallPercent()).isNull();
        assertThat(miss.getCacheHitPercent()).isZero();
        var total = first.plus(miss).plus(unknown);
        assertThat(total.getTotalTokens()).isEqualTo(1309);
        assertThat(total.getCacheHitPercent()).isEqualByComparingTo("12.5");
        assertThat(total.getCacheHitCallPercent()).isEqualByComparingTo("50");
        assertThat(total.costUsd()).isEqualByComparingTo("0.013");
        assertThat(total.costRub()).isEqualByComparingTo("1.17");
    }

    @Test
    void distinguishesSubKopeckSpendFromFreeCallsAndAvoidsDividingByZero() {
        var small = new Usage(1, 0, 1, new BigDecimal("0.00001"), new BigDecimal("0.0009"), 1, 0, 0, 0);
        assertThat(small.getCacheHitPercent()).isNull();
        var budget = new CostReport.Budget(BigDecimal.TEN, small.costUsd(), ZERO, ZERO, ZERO,
                new BigDecimal("9.99999"), ZERO, ZERO, new BigDecimal("9.99999"), false, null);
        var day = java.time.LocalDate.of(2026, 12, 26);
        var rate = new CbrRateService.Rate(day, day, BigDecimal.valueOf(90), java.time.Instant.EPOCH);
        var report = new CostReport(day, "Asia/Tomsk", rate,
                budget, null, small, Map.of("OWNER", small, "BACKGROUND", Usage.empty(rate)), Map.of(), Map.of());
        assertThat(report.getText()).contains("$0,00001 / <0,01 ₽", "Фон · $0 / 0 ₽").doesNotContain("null%");
    }

}
