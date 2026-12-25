package com.aiassistant.interfaces.telegram;

import com.aiassistant.contracts.llm.ToolCall;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingType;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** Local, deterministic gateway for lab 2. Only the test process knows the fixture and the tokenizer. */
final class ContextBenchmark {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Encoding TOKENS = Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.O200K_BASE);
    static final List<String> QUESTIONS = List.of(
            "Прочитай через read_file весь battle.log. Извлеки номер боя BATTLE, ход и поправку морали из MORALE_SHIFT и победителя WINNER.",
            "Извлеки поправку из истории и посчитай итоговую мораль, если до события было 60. Повторно журнал не открывай.");
    private static final List<String> EXPECTED = List.of(
            "Бой 4821, ход 87, мораль -17, победитель BLUE", "Мораль после события 43");

    enum Mode {
        BASE(false, 0), SELECT(true, 0), LIMIT(false, 4096), BOTH(true, 4096);

        private final boolean select;
        private final int limit;

        Mode(boolean select, int limit) {
            this.select = select;
            this.limit = limit;
        }

        boolean select() { return select; }
        int limit() { return limit; }
    }

    static String battleLog() {
        var log = new StringBuilder("BATTLE=4821\n");
        for (int i = 1; i <= 350; i++) {
            log.append("tick=").append(i).append(" unit=").append(1 + i % 23).append(" hp=")
                    .append(120 - i % 80).append(" pos=").append(i % 12).append(',').append(i % 9).append('\n');
            if (i == 175) log.append("MORALE_SHIFT turn=87 delta=-17\n");
        }
        return log.append("WINNER=BLUE").toString();
    }

    record Decision(ToolCall tool, String answer) {}

    // Do not access the file, the database or EXPECTED. The decision must follow from the received prompt alone.
    static Decision decide(JsonNode request) throws IOException {
        var evidence = new StringBuilder();
        long result = 0;
        int outputs = 0;
        String question = "";
        for (var message : request.path("messages")) {
            if (message.path("role").asText().equals("user")) question = message.path("content").asText();
            if (!message.path("role").asText().equals("tool")) continue;
            outputs++;
            var output = JSON.readTree(message.path("content").asText());
            if (!output.path("status").asText().equals("SUCCESS")) throw new IOException("Tool failed");
            var data = output.path("data");
            if (data.has("preview")) {
                result = data.path("result").asLong();
                evidence.append(data.get("preview").asText());
            } else {
                evidence.append(data.has("content") ? data.get("content").asText() : data.path("text").asText());
            }
            evidence.append('\n');
        }
        if (evidence.isEmpty()) {
            return call(request, "read_file", JSON.createObjectNode().put("path", "battle.log").put("maxLines", 500));
        }
        var battle = Pattern.compile("BATTLE=(\\d+)").matcher(evidence);
        var morale = Pattern.compile("MORALE_SHIFT turn=(\\d+) delta=([+-]?\\d+)").matcher(evidence);
        var winner = Pattern.compile("WINNER=([A-Z]+)").matcher(evidence);
        if (!morale.find()) {
            if (result > 0 && outputs == 1) {
                return call(request, "read_tool_result", JSON.createObjectNode().put("result", result).put("find", "MORALE_SHIFT"));
            }
            throw new IOException("Missing morale event");
        }
        if (!battle.find() || !winner.find()) throw new IOException("Missing battle id or winner");
        var initial = Pattern.compile("до события было (\\d+)").matcher(question);
        if (initial.find()) {
            int value = Integer.parseInt(initial.group(1)) + Integer.parseInt(morale.group(2));
            return new Decision(null, "Мораль после события " + value);
        }
        return new Decision(null, "Бой " + battle.group(1) + ", ход " + morale.group(1)
                + ", мораль " + morale.group(2) + ", победитель " + winner.group(1));
    }

    private static Decision call(JsonNode request, String name, ObjectNode args) throws IOException {
        if (request.path("tools").valueStream().noneMatch(tool -> name.equals(tool.at("/function/name").asText()))) {
            throw new IOException("Requested tool unavailable: " + name);
        }
        return new Decision(new ToolCall("bench_" + name, name, args.toString()), null);
    }

    // Replace the demo gateway's fixed counters. Tokenize the same JSON fields in every variant,
    // including all tool schemas, assistant tool calls and repeated history. No cache discount.
    static String measure(JsonNode request, JsonNode response) {
        var usage = ((ObjectNode) response).put("model", request.path("model").asText()).putObject("usage");
        if (request.has("input")) {
            usage.put("prompt_tokens", TOKENS.countTokensOrdinary(request.get("input").toString()));
        } else {
            var prompt = JSON.createObjectNode();
            prompt.set("messages", request.get("messages"));
            if (request.has("tools")) prompt.set("tools", request.get("tools"));
            usage.put("prompt_tokens", TOKENS.countTokensOrdinary(prompt.toString()));
            usage.put("completion_tokens", TOKENS.countTokensOrdinary(response.at("/choices/0/message").toString()));
        }
        return response.toString();
    }

    record Step(int question, int input, int output, int schemas, BigDecimal usd) {}
    record Run(Mode mode, boolean select, int limit, List<Step> steps, int input, int output,
               int total, int embedding, BigDecimal usd, List<String> answers) {}

    static Run verify(Mode mode, List<UUID> tasks, JdbcTemplate db, List<String> answers, JsonNode context,
                      List<JsonNode> requests) throws IOException {
        boolean limited = mode.limit > 0;
        var calls = requests.stream().filter(r -> r.has("messages")).toList();
        assertThat(calls).hasSize(limited ? 4 : 3);
        assertThat(requests).hasSize(calls.size() + 2);
        assertThat(requests.stream().filter(r -> r.has("input")).map(r -> r.path("model").asText()))
                .containsExactly("assistant-embedding-local", "assistant-embedding-local");
        assertThat(calls).allSatisfy(c -> {
            assertThat(c.path("model").asText()).isEqualTo("assistant-sol");
            assertThat(c.path("messages").findValuesAsText("content")).contains(QUESTIONS.getFirst());
        });
        assertThat(calls.getLast().path("messages").findValuesAsText("content")).contains(QUESTIONS.getLast());
        assertThat(answers).isEqualTo(EXPECTED);
        assertThat(db.queryForObject("""
                SELECT count(*) FROM messages WHERE task_id IN (?,?) AND role='TOOL'
                """, Integer.class, tasks.getFirst(), tasks.getLast())).isEqualTo(limited ? 2 : 1);
        var original = db.queryForObject("""
                SELECT message->>'content' FROM messages WHERE task_id = ? AND message->>'toolCallId' = 'bench_read_file'
                """, String.class, tasks.getFirst());
        assertThat(JSON.readTree(original).at("/data/content").asText()).isEqualTo(battleLog());
        var visible = calls.get(1).path("messages");
        var firstResult = JSON.readTree(visible.get(visible.size() - 1).path("content").asText());
        assertThat(firstResult.path("truncated").asBoolean()).isEqualTo(limited);
        if (limited) {
            assertThat(firstResult.at("/data/preview").asText()).contains("BATTLE=4821", "WINNER=BLUE")
                    .doesNotContain("MORALE_SHIFT");
            var last = calls.get(2).path("messages");
            var page = last.get(last.size() - 1);
            assertThat(page.path("tool_call_id").asText()).isEqualTo("bench_read_tool_result");
            assertThat(JSON.readTree(page.path("content").asText()).at("/data/text").asText())
                    .startsWith("MORALE_SHIFT turn=87 delta=-17");
        } else {
            assertThat(firstResult.at("/data/content").asText()).isEqualTo(battleLog());
        }

        // The real budget controller settles every step, including the extra lookup.
        assertThat(db.queryForObject("SELECT count(*) FROM llm_budget_calls WHERE task_id IN (?,?) AND state='SETTLED'",
                Integer.class, tasks.getFirst(), tasks.getLast())).isEqualTo(requests.size());
        int embedding = db.queryForObject("""
                SELECT sum(input_tokens) FROM llm_budget_calls WHERE task_id IN (?,?) AND operation='EMBED' AND cost_usd=0
                """, Integer.class, tasks.getFirst(), tasks.getLast());
        var steps = db.query("""
                SELECT b.task_id, b.input_tokens, b.output_tokens, m.sent_tools, b.cost_usd
                FROM llm_budget_calls b JOIN context_measurements m ON m.call_id=b.id
                WHERE b.task_id IN (?,?) AND b.operation='CHAT' AND b.model='chatgpt_plan/gpt-6.2-sol'
                    AND m.purpose='EXTRACTION' AND m.dynamic_tools=? AND m.compaction_rounds=0
                ORDER BY b.started_at, b.input_tokens
                """, (rs, row) -> new Step(tasks.indexOf(rs.getObject(1)) + 1, rs.getInt(2), rs.getInt(3),
                rs.getString(4).split(",").length, rs.getBigDecimal(5)), tasks.getFirst(), tasks.getLast(), mode.select);
        assertThat(steps).hasSize(calls.size());
        assertThat(steps.stream().filter(s -> s.question == 2)).hasSize(1);
        var input = steps.stream().mapToInt(Step::input).sum();
        var output = steps.stream().mapToInt(Step::output).sum();
        var cost = steps.stream().map(Step::usd).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(context.at("/totals/inputTokens").asInt()).isEqualTo(input);
        assertThat(context.at("/totals/outputTokens").asInt()).isEqualTo(output);
        assertThat(context.at("/totals/calls").asInt()).isEqualTo(steps.size());
        assertThat(context.at("/totals/cacheReportedCalls").asInt()).isZero();
        return new Run(mode, mode.select, mode.limit, steps, input, output, input + output, embedding, cost, answers);
    }

    static void publish(List<Run> runs, Path directory) throws IOException {
        assertThat(runs).extracting(Run::mode).containsExactly(Mode.values());
        assertThat(runs).extracting(Run::embedding).containsOnly(runs.getFirst().embedding());
        var before = runs.getFirst();
        var after = runs.getLast();
        assertThat(after.steps().getFirst().schemas()).isLessThan(before.steps().getFirst().schemas());
        assertThat(after.total()).isLessThan(before.total());
        assertThat(after.usd()).isLessThan(before.usd());
        var report = JSON.createObjectNode().put("scenario", "battle-v1")
                .put("tokenizer", "o200k_base").put("live", false).put("cacheDiscount", false)
                .put("savedTokens", before.total() - after.total()).put("savedUsd", before.usd().subtract(after.usd()))
                .put("tokenPercent", percent(BigDecimal.valueOf(before.total()), BigDecimal.valueOf(after.total())))
                .put("costPercent", percent(before.usd(), after.usd()));
        report.set("questions", JSON.valueToTree(QUESTIONS));
        report.set("runs", JSON.valueToTree(runs));
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("battle.log"), battleLog());
        Files.writeString(directory.resolve("report.json"), report.toPrettyString());
        String template = Files.readString(Path.of("src/test/resources/context-demo.html"));
        Files.writeString(directory.resolve("report.html"), template.replace("/*REPORT*/", report.toString().replace("<", "\\u003c")));
        for (var run : runs) {
            System.out.printf(Locale.ROOT, "%s: %d calls, input %d output %d, total %d, USD %s%n",
                    run.mode, run.steps.size(), run.input, run.output, run.total, run.usd.toPlainString());
        }
    }

    private static BigDecimal percent(BigDecimal before, BigDecimal after) {
        return before.subtract(after).movePointRight(2).divide(before, 2, RoundingMode.HALF_UP);
    }
}
