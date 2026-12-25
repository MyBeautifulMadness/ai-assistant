package com.aiassistant.context;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.llm.Message;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.contracts.memory.StoredMessage;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ToolResultLimiterTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ToolResultLimiter limiter = new ToolResultLimiter(json, 4096);

    @Test
    void preservesStatusBothStreamsAndSourceLimitInAValidJsonMessage() throws Exception {
        var result = json.createObjectNode().put("status", "ERROR").put("truncated", true);
        result.putObject("error").put("code", "TOOL_FAILED").put("message", "Command failed").put("retryable", false);
        result.putObject("data").put("stdout", "first" + "Ю\\\n😀".repeat(9000) + "last")
                .put("stderr", "before" + "e".repeat(3000) + "after")
                .put("exitCode", 17).put("outputTruncated", true).put("timedOut", false);
        var original = row(4, result.toString());
        var preview = limiter.previews(List.of(original), 31744, 641).get(4L);
        assertThat(preview.message().getToolCallId()).isEqualTo(original.getMessage().getToolCallId());
        assertThat(limiter.cost(preview.message())).isLessThanOrEqualTo(4096);
        assertThat(preview.saved()).isEqualTo(limiter.cost(original.getMessage()) - limiter.cost(preview.message()));
        var reduced = json.readTree(preview.message().getContent());
        assertThat(reduced.path("status").asText()).isEqualTo("ERROR");
        assertThat(reduced.at("/error/code").asText()).isEqualTo("TOOL_FAILED");
        assertThat(reduced.at("/data/stdout").asText()).startsWith("first").endsWith("last").doesNotContain("�");
        assertThat(reduced.at("/data/stderr").asText()).startsWith("before").endsWith("after");
        assertThat(reduced.at("/data/exitCode").asInt()).isEqualTo(17);
        assertThat(reduced.at("/data/timedOut").isBoolean()).isTrue();
        assertThat(reduced.at("/data/sourceTruncated").asBoolean()).isTrue();
        assertThat(original.getMessage().getContent()).isEqualTo(result.toString());
    }

    @Test
    void boundsAccumulatedResultsAndPrioritizesRecentOnes() {
        var data = json.createObjectNode().put("status", "SUCCESS");
        data.putObject("data").put("content", "details ".repeat(400));
        var small = row(1, "{}");
        var outputs = List.of(small, row(2, data.toString()), row(3, data.toString()), row(4, data.toString()));
        var previews = limiter.previews(outputs, 18000, 641);
        assertThat(previews.keySet()).containsExactlyInAnyOrder(2L, 3L);
        int cost = outputs.stream().mapToInt(row -> limiter.cost(row.getMessage())).sum();
        assertThat(cost - previews.values().stream().mapToInt(ToolResultLimiter.Preview::saved).sum()).isLessThanOrEqualTo(6000);
        assertThat(new ToolResultLimiter(json, 0).previews(outputs, 18000, 641)).isEmpty();
    }

    @Test
    void includesReaderOverheadWhenCrossingTheLimitByOne() {
        var data = json.createObjectNode().put("status", "SUCCESS");
        var body = data.putObject("data").put("content", "");
        int overhead = limiter.cost(row(1, data.toString()).getMessage());
        body.put("content", "x".repeat(4096 - overhead));
        assertThat(limiter.previews(List.of(row(1, data.toString())), 31744, 641)).isEmpty();
        body.put("content", body.path("content").asText() + "y");
        var reduced = limiter.previews(List.of(row(1, data.toString())), 31744, 641).get(1L);
        assertThat(limiter.cost(reduced.message()) + 641).isLessThanOrEqualTo(4097);
    }

    @Test
    void pagesReassembleExactlyWithUnicodeAndEscapesAndSearchStartsAtOffset() {
        String content = "😀Ошибка№1\n" + "🌟\\\"\r\n𐐷".repeat(1200) + "Ошибка№2";
        StringBuilder all = new StringBuilder();
        int offset = 0;
        for (int i = 0; i < 100; i++) {
            var result = limiter.page(content, 3, offset, "", "page");
            var page = result.getData();
            assertThat(page.path("offset").asInt()).isEqualTo(offset);
            all.append(page.path("text").asText());
            if (!page.has("nextOffset")) break;
            assertThat(page.path("nextOffset").asInt()).isGreaterThan(offset);
            offset = page.path("nextOffset").asInt();
        }
        assertThat(all.toString()).isEqualTo(content);
        assertThat(limiter.page(content, 3, 2, "Ошибка", "page").getData().path("text").asText()).isEqualTo("Ошибка№2");
        assertThat(limiter.page(content, 3, 0, "missing", "page").getData().path("found").asBoolean(true)).isFalse();
        assertThatThrownBy(() -> limiter.page(content, 3, content.length() + 1, "", "page"))
                .isInstanceOf(ContractException.class);
        assertThatThrownBy(() -> limiter.page(content, 3, 0, "x".repeat(257), "page"))
                .isInstanceOf(ContractException.class);
    }

    private StoredMessage row(long sequence, String content) {
        return new StoredMessage(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), sequence, (int) sequence,
                new Message(Role.TOOL, content, List.of(), "tool-" + sequence), Instant.now());
    }
}
