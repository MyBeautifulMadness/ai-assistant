package com.aiassistant.gateway;

import com.aiassistant.budget.BudgetController;
import com.aiassistant.observability.TaskTelemetry;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;

import static org.mockito.Mockito.*;

/** For protocol tests without a database or model discovery endpoint. */
public final class GatewayFixture {
    private GatewayFixture() {}

    public static LiteLlmClient client(ObjectMapper json, String url, String key, int dimensions) {
        return client(json, url, key, dimensions, TaskTelemetry.local());
    }

    public static LiteLlmClient client(ObjectMapper json, String url, String key, int dimensions, TaskTelemetry telemetry) {
        var budget = mock(BudgetController.class);
        var hold = mock(BudgetController.Hold.class);
        when(budget.reserve(any(), any(), anyBoolean(), anyInt(), anyInt())).thenReturn(hold);
        when(hold.maximum()).thenReturn(BigDecimal.ONE);
        when(hold.settle(any())).thenReturn(BigDecimal.ZERO);
        return new LiteLlmClient(json, url, key, dimensions, telemetry, budget);
    }
}
