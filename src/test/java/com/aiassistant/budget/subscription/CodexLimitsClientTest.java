package com.aiassistant.budget.subscription;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.time.Instant;

import static org.assertj.core.api.Assertions.*;

class CodexLimitsClientTest {
    private final ObjectMapper json = new ObjectMapper();
    private final StringWriter requests = new StringWriter();

    private CodexLimitsClient.Reading read(String response) throws IOException {
        return new CodexLimitsClient("", json).exchange(new BufferedReader(new StringReader(
                "{\"id\":1,\"result\":{}}\n{\"method\":\"account/updated\"}\n" + response)),
                new BufferedWriter(requests));
    }

    @Test
    void selectsCodexByIdAndWindowsByDurationAndOnlyRequestsLimits() throws Exception {
        var value = read("""
                {"id":2,"result":{"rateLimits":{"limitId":"other"},"rateLimitsByLimitId":{"codex":{
                  "planType":"plus","primary":{"windowDurationMins":10080,"usedPercent":74,"resetsAt":1800000001},
                  "secondary":{"windowDurationMins":300,"usedPercent":5,"resetsAt":1800000000}}}}}
                """.replace("\n", ""));
        assertThat(value.fiveHour().getRemainingPercent()).isEqualTo(95);
        assertThat(value.weekly().getRemainingPercent()).isEqualTo(26);
        assertThat(value.weekly().resetsAt()).isEqualTo(Instant.ofEpochSecond(1800000001));
        var methods = new java.util.ArrayList<String>();
        for (String line : requests.toString().lines().toList()) {
            methods.add(json.readTree(line).path("method").asText());
        }
        assertThat(methods).containsExactly("initialize", "initialized", "account/rateLimits/read");
    }

    @Test
    void missingWindowIsNotReportedAsFull() throws Exception {
        var value = read("""
                {"id":2,"result":{"rateLimits":{"primary":{"usedPercent":100,"windowDurationMins":10080}}}}
                """);
        assertThat(value.fiveHour()).isNull();
        assertThat(value.weekly().getRemainingPercent()).isZero();
        assertThat(value.weekly().resetsAt()).isNull();
    }

    @Test
    void refusesInvalidNumbersAndNeverIncludesRpcErrorInPublicFailure() {
        for (String invalid : new String[] {"null", "101", "-1", "\"0\"", "0.5"}) {
            assertThatThrownBy(() -> read("""
                    {"id":2,"result":{"rateLimits":{"primary":{"usedPercent":%s,"windowDurationMins":300}}}}
                    """.formatted(invalid))).isInstanceOf(IOException.class);
        }
        assertThatThrownBy(() -> read("{\"id\":2,\"error\":{\"message\":\"private\"}}"))
                .isInstanceOf(IOException.class).hasMessageNotContaining("private");
    }
}
