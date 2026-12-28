package com.aiassistant.project;

import com.aiassistant.budget.BudgetController;
import com.aiassistant.contracts.llm.ChatRequest.Purpose;
import com.aiassistant.gateway.ModelInfoService;
import org.springframework.stereotype.Component;

import java.time.Instant;

@Component
class ProjectAdmission {
    private final ProjectWindow window;
    private final ModelInfoService models;
    private final BudgetController budget;

    ProjectAdmission(ProjectWindow window, ModelInfoService models, BudgetController budget) {
        this.window = window;
        this.models = models;
        this.budget = budget;
    }

    record Decision(boolean ready, String detail) {}

    boolean routesAvailable() {
        return models.snapshot(Instant.now().plusSeconds(2)).routed();
    }

    // Preview only. The gateway still reselects and reserves under the daily ledger lock.
    Decision check(Purpose purpose) {
        Instant now = Instant.now();
        var reason = window.waitReason(now);
        if (reason != null) return new Decision(false, reason);
        if (!routesAvailable()) {
            return new Decision(false, "Жду маршрутов подписки Astra и Sol · /model.");
        }
        var state = budget.preflight();
        if (state.ownerBusy()) return new Decision(false, "Выполняю поручение владельца.");
        var pause = state.getBackgroundPause();
        if (pause != null) return new Decision(false, pause.text());
        return new Decision(state.allowsPlan(purpose), state.planSummary(purpose));
    }
}
