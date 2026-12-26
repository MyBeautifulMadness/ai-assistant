package com.aiassistant.context;

import com.aiassistant.budget.PlanRouting;
import com.aiassistant.contracts.llm.ChatRequest.Purpose;
import com.aiassistant.contracts.memory.ContextBreakdown.Calibration;
import com.aiassistant.context.TokenCalibration.Sample;
import com.aiassistant.contracts.tool.ToolDefinition;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.EncodingType;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ChatTokensTest {
    @Test
    void countsRussianCodeAndSpecialMarkersAsOrdinaryText() {
        var encoding = Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.O200K_BASE);
        String text = "Проверь мораль отряда 👋\nif (morale < 0) return; <|endoftext|>";
        assertThat(ChatTokens.text(text)).isEqualTo(encoding.countTokensOrdinary(text));
        String prefix = " ".repeat(2047);
        assertThat(ChatTokens.text(prefix + "🔎")).isEqualTo(encoding.countTokensOrdinary(prefix + "🔎"));
        assertThat(ChatTokens.text(null)).isZero();
    }

    @Test
    void learnsGraduallyAndResistsOutliersWithoutCompoundingItsOwnMargin() {
        var cold = TokenCalibration.fit("p", List.of());
        assertThat(cold.forecast(1000)).isEqualTo(1000);
        assertThat(cold.guarded(1000)).isEqualTo(1080);
        var first = TokenCalibration.fit("p", List.of(new Sample(1000, 1200)));
        assertThat(first.offsetTokens()).isEqualTo(25);
        assertThat(first.marginPercent()).isGreaterThan(8);
        var fit = TokenCalibration.fit("p", Collections.nCopies(8, new Sample(1000, 1100)));
        assertThat(fit.samples()).isEqualTo(8);
        assertThat(fit.offsetTokens()).isEqualTo(100);
        assertThat(fit.forecast(1000)).isEqualTo(1100);
        assertThat(fit.forecast(10000)).isEqualTo(10100);
        assertThat(fit.guarded(1000)).isEqualTo(1144);
        var noisy = new java.util.ArrayList<>(Collections.nCopies(8, new Sample(1000, 1100)));
        noisy.add(new Sample(1000, 1900));
        assertThat(TokenCalibration.fit("p", noisy).offsetTokens()).isEqualTo(100);
        assertThat(TokenCalibration.fit("p", noisy).marginPercent()).isEqualTo(25);
        var low = TokenCalibration.fit("p", Collections.nCopies(24, new Sample(1000, 510)));
        assertThat(low.forecast(10000)).isEqualTo(9744);
        assertThat(low.forecast(500)).isEqualTo(450);
        assertThat(fit.forecast(200)).isEqualTo(250);
        assertThat(new Calibration(1100, 8, 8, 0, null).forecast(2000)).isEqualTo(2200);
    }

    @Test
    void profileSeparatesToolResultsAndParameterChangesButIgnoresObjectAndToolOrder() throws Exception {
        var json = new ObjectMapper();
        var a = new ToolDefinition("read", "read", json.readTree("{\"type\":\"string\",\"enum\":[\"x\"]}"));
        var copy = new ToolDefinition("read", "read", json.readTree("{\"enum\":[\"x\"],\"type\":\"string\"}"));
        var changed = new ToolDefinition("read", "read", json.readTree("{\"enum\":[\"y\"],\"type\":\"string\"}"));
        var b = new ToolDefinition("list", "list", json.createObjectNode());
        String scope = TokenCalibration.profile(json, List.of(a, b), false, true);
        assertThat(scope).isEqualTo(TokenCalibration.profile(json, List.of(b, copy), false, true))
                .isNotEqualTo(TokenCalibration.profile(json, List.of(changed, b), false, true))
                .isNotEqualTo(TokenCalibration.profile(json, List.of(a, b), true, true))
                .isNotEqualTo(TokenCalibration.profile(json, List.of(a, b), false, false));
    }

    @Test
    void namespaceIsPaidOnceAndComplexMcpSchemasRetainTheirContents() throws Exception {
        var json = new ObjectMapper();
        var base = new ToolDefinition("read", "Read", json.readTree("{\"type\":\"object\"}"));
        var full = new ToolDefinition("list", "List", json.readTree("""
                {"type":"object","properties":{"files":{"type":"array","items":{"type":"string","enum":["a","b"]}}}}
                """));
        var original = full.getParameters();
        assertThat(ChatTokens.definitions(List.of(), true)).isZero();
        int one = ChatTokens.definitions(List.of(base), true);
        int two = ChatTokens.definitions(List.of(full), true);
        assertThat(two).isGreaterThan(one);
        assertThat(ChatTokens.definitions(List.of(base, full), true)).isBetween(two + 1, one + two - 1);
        assertThat(full.getParameters()).isEqualTo(original);
        var complex = new ToolDefinition("complex", "complex", json.createObjectNode()
                .put("type", "object").put("pattern", "custom ".repeat(512)));
        assertThat(ChatTokens.definitions(List.of(complex), true)).isGreaterThan(512);
    }

    @Test
    void predictionFollowsRoutingExceptWhenTheBudgetCanChangeTheModel() {
        assertThat(PlanRouting.planningRoute(Purpose.ANALYSIS, true)).isEmpty();
        assertThat(PlanRouting.planningRoute(Purpose.ANALYSIS, false)).endsWith("astra");
        assertThat(PlanRouting.planningRoute(Purpose.REVIEW, true)).endsWith("astra");
        assertThat(PlanRouting.planningRoute(Purpose.DEVELOPMENT, false)).endsWith("sol");
    }
}
