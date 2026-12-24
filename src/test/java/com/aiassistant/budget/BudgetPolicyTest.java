package com.aiassistant.budget;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.llm.TokenUsage;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;

import static com.aiassistant.budget.ModelTariff.*;
import static java.math.BigDecimal.ZERO;
import static org.assertj.core.api.Assertions.*;

class BudgetPolicyTest {
    @Test
    void solPricesIncludeLongPromptsAndFullOutputEvenWithSmallLocalLimit() {
        assertThat(SOL.maximum(1, 0)).isEqualByComparingTo("6.53");
        assertThat(SOL.cost(new TokenUsage(100, 10, 50, 20))).isEqualByComparingTo("0.000215");
        assertThat(SOL.cost(new TokenUsage(272_001, 1))).isEqualByComparingTo("1.088019");
        assertThat(SOL.cost(new TokenUsage(272_000, 128_000, 0, 272_000)))
                .isEqualByComparingTo(SOL.shortRequestReserve()).isEqualByComparingTo("1.96");
        assertThat(ASTRA.shortRequestReserve()).isEqualByComparingTo("7.84");
    }

    @Test
    void comparesUnroundedSharesOfEffectiveBackgroundQuota() {
        assertThat(PlanRouting.mode(ZERO, ZERO)).isEqualTo(PlanRouting.Mode.STOP);
        assertThat(mode("10")).isEqualTo(PlanRouting.Mode.NORMAL);
        assertThat(mode("9.9999")).isEqualTo(PlanRouting.Mode.SOL_ONLY);
        assertThat(mode("3")).isEqualTo(PlanRouting.Mode.SOL_ONLY);
        assertThat(mode("2.9999")).isEqualTo(PlanRouting.Mode.STOP);
    }

    private static PlanRouting.Mode mode(String remaining) {
        var amount = new BigDecimal(remaining);
        return PlanRouting.mode(amount, new BigDecimal("100").subtract(amount));
    }

    @Test
    void pricesStandardAndLongContextsIncludingCacheAndFullPlanOutput() {
        assertThat(ASTRA.maximum(1, 0)).isEqualByComparingTo("26.12");
        assertThat(ASTRA.cost(new TokenUsage(100, 10, 50, 20))).isEqualByComparingTo("0.00086");
        assertThat(ASTRA.cost(new TokenUsage(272_000, 0))).isEqualByComparingTo("2.176");
        assertThat(ASTRA.cost(new TokenUsage(272_001, 1))).isEqualByComparingTo("4.352076");
        assertThat(ASTRA.cost(new TokenUsage(922_000, 128_000, 0, 922_000)))
                .isEqualByComparingTo(ASTRA.maximum(1024, 0));
        assertThat(MINI.cost(new TokenUsage(100, 10, 50, 0))).isEqualByComparingTo("0.00001725");
        assertThat(EMBEDDING.maximum(0, 1)).isEqualByComparingTo("0.00016384");
        assertThat(EMBEDDING.maximum(0, 100)).isEqualByComparingTo("0.006");
        assertThat(LOCAL_EMBEDDING.cost(new TokenUsage(100, 0))).isZero();
        assertThat(LOCAL_CHAT.maximum(1000, 0)).isZero();
        assertThatThrownBy(() -> new TokenUsage(50, 0, 40, 11)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> resolve("unknown", true)).isInstanceOf(ContractException.class);
        assertThatThrownBy(() -> resolve("openai/text-embedding-3-small", true)).isInstanceOf(ContractException.class);
    }

    @Test
    void steadySupplyOfSmallRequestsUsesAboutNinetyFivePercentOfBackgroundQuota() {
        LocalDate day = LocalDate.of(2026, 12, 23);
        ZoneId zone = ZoneId.of("Asia/Tomsk");
        var start = day.atStartOfDay(zone).toInstant();
        BigDecimal sum = ZERO;
        // A ready request each minute. Refused requests cost nothing.
        for (int minute = 0; minute < 1440; minute++) {
            var budget = BudgetStatus.calculate(day, zone, BigDecimal.ONE, sum, ZERO, ZERO, sum, false);
            if (!start.plusSeconds(minute * 60L).isBefore(budget.nextBackgroundAt())
                    && MINI.maximum(1000, 0).compareTo(budget.backgroundAvailableUsd()) <= 0) {
                sum = sum.add(MINI.cost(new TokenUsage(10_000, 1000)));
            }
        }
        assertThat(sum).isBetween(new BigDecimal("0.807"), new BigDecimal("0.810"));
    }

    @Test
    void pacesOnRealDayLengthAndShrinksBackgroundTargetWhenOwnerSpends() {
        var day = LocalDate.of(2026, 3, 29);
        var zone = ZoneId.of("Europe/Berlin");
        var start = day.atStartOfDay(zone).toInstant();
        var half = new BigDecimal("40.375");
        var limit = new BigDecimal("100");
        var morning = BudgetStatus.calculate(day, zone, limit, half, ZERO, ZERO, half, false);
        assertThat(morning.ownerReserveUsd()).isEqualByComparingTo("15");
        assertThat(morning.backgroundTargetUsd()).isEqualByComparingTo("80.75");
        assertThat(morning.nextBackgroundAt()).isEqualTo(start.plusSeconds(23 * 1800));
        var busy = BudgetStatus.calculate(day, zone, limit, half, new BigDecimal("50"), ZERO, half, false);
        assertThat(busy.backgroundTargetUsd()).isEqualByComparingTo("47.5");
        assertThat(busy.nextBackgroundAt()).isAfter(morning.nextBackgroundAt());
        var done = BudgetStatus.calculate(day, zone, limit, new BigDecimal("80.75"), ZERO, ZERO,
                new BigDecimal("80.75"), false);
        assertThat(done.nextBackgroundAt()).isEqualTo(done.resetsAt());
    }
}
