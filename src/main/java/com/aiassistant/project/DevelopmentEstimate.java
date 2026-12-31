package com.aiassistant.project;

import com.aiassistant.budget.PlanRouting;
import com.aiassistant.contracts.llm.ChatRequest.Purpose;
import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** A planning scenario for development and independent code review. Never used as spending authorization. */
record DevelopmentEstimate(int steps, int criteria, int risks, int minSol, int maxSol, int reviewParts) {
    static DevelopmentEstimate from(JsonNode plan, int reviewParts) {
        if (reviewParts<1 || reviewParts>8) throw new IllegalArgumentException("Invalid review size");
        int steps = plan.path("steps").size();
        int criteria = plan.path("checks").size();
        int risks = plan.path("risks").size();
        int parts = DevelopmentPlan.create(plan.path("steps"),true).size();
        return new DevelopmentEstimate(steps, criteria, risks, parts, parts + 4, reviewParts);
    }

    private static BigDecimal cost(int solCalls, int reviews, int input, int output) {
        return PlanRouting.forecast(Purpose.DEVELOPMENT, input, output).multiply(BigDecimal.valueOf(solCalls))
                .add(PlanRouting.forecast(Purpose.REVIEW, input, Math.min(output,CodeReview.OUTPUT)).multiply(BigDecimal.valueOf(reviews)));
    }

    BigDecimal low() { return cost(minSol, reviewParts, 6000, 1000).setScale(3, RoundingMode.DOWN); }
    BigDecimal high() { return cost(maxSol, 3 * reviewParts, 12000, 6000).setScale(3, RoundingMode.UP); }

    String summary() {
        int min = minSol + reviewParts;
        int max = maxSol + 3 * reviewParts;
        String size = max <= 8 ? "низкая" : max <= 15 ? "средняя" : "высокая";
        return "Сложность · " + size + " · " + min + "–" + max + " вызовов · "
                + min + "–" + (max * 4) + " мин активной работы · $" + low() + "–$" + high();
    }

    String describe() {
        return summary() + "\nПредварительная оценка разработки и ревью кода по тарифам API, без резерва."
                + "\nШагов " + steps + " · критериев " + criteria + " · рисков " + risks
                + "\nSol · " + minSol + " частей, до двух исправлений сборки и двух возвратов после ревью."
                + "\nСверх прогноза возможны до двух исправлений кода на промежуточную часть, до двух исправлений ответа и двух дополнений контекста на операцию, а также согласованные повторы после сбоев."
                + "\nAstra · 1–3 прохода. В расчёте частей на проход · " + reviewParts
                + ". До первого отчёта предполагается одна часть. Фактически до восьми на проход."
                + "\nНа вызов заложено 6–12 тыс. входных и 1–6 тыс. выходных токенов (Astra до 4 096) без кэша, 1–4 мин."
                + "\nБез ожидания CI, квоты и владельца. Фактический расход — /cost.";
    }
}
