package com.aiassistant.project;

import com.aiassistant.budget.PlanRouting;
import com.aiassistant.contracts.llm.ChatRequest.Purpose;
import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** A planning scenario for the future code worker. Never used as spending authorization. */
record DevelopmentEstimate(int steps, int criteria, int risks, int minSol, int maxSol) {
    static DevelopmentEstimate from(JsonNode plan) {
        int steps = plan.path("steps").size();
        int criteria = plan.path("checks").size();
        int risks = plan.path("risks").size();
        // Optimistic: pair related steps and checks. Conservative: one turn each plus fixes.
        int min = Math.ceilDiv(steps, 2) + Math.ceilDiv(criteria, 2);
        return new DevelopmentEstimate(steps, criteria, risks, min, steps + criteria + risks);
    }

    private static BigDecimal cost(int solCalls, int reviews, int input, int output) {
        return PlanRouting.forecast(Purpose.DEVELOPMENT, input, output).multiply(BigDecimal.valueOf(solCalls))
                .add(PlanRouting.forecast(Purpose.REVIEW, input, output).multiply(BigDecimal.valueOf(reviews)));
    }

    BigDecimal low() { return cost(minSol, 1, 6000, 1000).setScale(3, RoundingMode.DOWN); }
    BigDecimal high() { return cost(maxSol, 2, 12000, 2500).setScale(3, RoundingMode.UP); }

    String summary() {
        int min = minSol + 1;
        int max = maxSol + 2;
        String size = max <= 8 ? "низкая" : max <= 15 ? "средняя" : "высокая";
        return "Сложность · " + size + " · " + min + "–" + max + " вызовов · "
                + min + "–" + (max * 3) + " мин активной работы · $" + low() + "–$" + high();
    }

    String describe() {
        return summary() + "\nПредварительная оценка разработки и ревью кода по тарифам API, без резерва."
                + "\nШагов " + steps + " · критериев " + criteria + " · рисков " + risks
                + "\nSol · " + minSol + "–" + maxSol + " вызовов. От одного на пару шагов и пару проверок"
                + " до одного на каждый шаг, критерий и риск.\nAstra · 1–2 ревью кода."
                + "\nНа вызов заложено 6–12 тыс. входных и 1–2,5 тыс. выходных токенов без кэша, 1–3 мин."
                + "\nБез ожидания CI, квоты и владельца. Фактический расход аналитики — /cost.";
    }
}
