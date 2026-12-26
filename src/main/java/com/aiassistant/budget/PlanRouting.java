package com.aiassistant.budget;

import com.aiassistant.contracts.llm.ChatRequest.Purpose;

import java.math.BigDecimal;

/** The owner and background share a classifier, but only background work has percentage gates. */
public final class PlanRouting {
    public static final String SOL_ALIAS = "assistant-sol";

    public enum Mode { NORMAL, SOL_ONLY, STOP }

    public static boolean supported(String primary, String secondary) {
        return ModelTariff.ASTRA.route().equals(primary) && ModelTariff.SOL.route().equals(secondary);
    }

    public static String planningRoute(Purpose purpose, boolean background) {
        // Only the budget lock can resolve background ANALYSIS. Avoid applying the wrong model's correction.
        return background && purpose == Purpose.ANALYSIS ? "" : tariff(purpose, null).route();
    }

    public static String identity(boolean sol) {
        return "The actual model serving this call is " + (sol ? "GPT-6.2 Sol." : "GPT-6.3 Astra.");
    }

    static ModelTariff tariff(Purpose purpose, BudgetStatus background) {
        return switch (purpose) {
            case ARCHITECTURE, REVIEW, COMPLEX_LOGIC, DIAGNOSIS -> ModelTariff.ASTRA;
            case ANALYSIS -> background != null && (background.getRoutingMode() != Mode.NORMAL
                    || background.backgroundAvailableUsd().compareTo(ModelTariff.ASTRA.shortRequestReserve()) < 0)
                    ? ModelTariff.SOL : ModelTariff.ASTRA;
            case GENERAL, DEVELOPMENT, EXTRACTION, COMPACTION -> ModelTariff.SOL;
        };
    }

    static String reason(Purpose purpose, BudgetStatus background, ModelTariff tariff) {
        if (background != null && background.getRoutingMode() == Mode.SOL_ONLY) {
            return purpose.name() + "_BELOW_10_PERCENT";
        }
        if (purpose == Purpose.ANALYSIS && tariff == ModelTariff.SOL) return "ANALYSIS_ASTRA_RESERVE_UNAVAILABLE";
        return purpose.name();
    }

    static Mode mode(BigDecimal remaining, BigDecimal committed) {
        // Use the effective background allocation after owner activity. Do not round at 3% or 10%.
        BigDecimal quota = remaining.add(committed);
        BigDecimal scaled = remaining.movePointRight(2);
        if (quota.signum() <= 0 || scaled.compareTo(quota.multiply(BigDecimal.valueOf(3))) < 0) return Mode.STOP;
        return scaled.compareTo(quota.movePointRight(1)) < 0 ? Mode.SOL_ONLY : Mode.NORMAL;
    }

    private PlanRouting() {}
}
