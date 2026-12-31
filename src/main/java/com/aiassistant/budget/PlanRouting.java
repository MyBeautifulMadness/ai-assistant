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

    public static Purpose independentReviewer(String author) {
        if (ModelTariff.ASTRA.route().equals(author)) return Purpose.PLAN_REVIEW_SOL;
        if (ModelTariff.SOL.route().equals(author)) return Purpose.PLAN_REVIEW_ASTRA;
        throw new IllegalArgumentException("Expected a recorded plan route");
    }

    public static Purpose planPurpose(String stage, String author) {
        return switch (stage) {
            case "ANALYSIS" -> Purpose.ANALYSIS;
            case "DEVELOPMENT" -> Purpose.DEVELOPMENT;
            case "REVIEW" -> Purpose.REVIEW;
            case "PLAN_REVIEW" -> independentReviewer(author);
            case "PLAN_REVISION" -> independentReviewer(author) == Purpose.PLAN_REVIEW_SOL
                    ? Purpose.PLAN_REVISION_ASTRA : Purpose.PLAN_REVISION_SOL;
            default -> throw new IllegalArgumentException("Invalid plan stage");
        };
    }

    public static String display(String route) {
        return ModelTariff.displayName(route);
    }

    public static BigDecimal forecast(Purpose purpose, int input, int output) {
        return tariff(purpose, null).cost(new com.aiassistant.contracts.llm.TokenUsage(input, output));
    }

    static ModelTariff tariff(Purpose purpose, BudgetStatus background) {
        return switch (purpose) {
            case PLAN_REVISION_ASTRA, PLAN_REVIEW_ASTRA, ARCHITECTURE, REVIEW, COMPLEX_LOGIC, DIAGNOSIS -> ModelTariff.ASTRA;
            case ANALYSIS -> background != null && (background.getRoutingMode() != Mode.NORMAL
                    || background.backgroundAvailableUsd().compareTo(ModelTariff.ASTRA.shortRequestReserve()) < 0)
                    ? ModelTariff.SOL : ModelTariff.ASTRA;
            case PLAN_REVISION_SOL, PLAN_REVIEW_SOL, GENERAL, DEVELOPMENT, EXTRACTION, COMPACTION, BACKLOG -> ModelTariff.SOL;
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
