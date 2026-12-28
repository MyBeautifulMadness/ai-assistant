package com.aiassistant.project;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** The model supplies facts and relationships. Only application code creates Markdown and Mermaid syntax. */
record AnalysisDocument(JsonNode report, String summary, String markdown, String diagram, List<Question> questions) {
    record Question(String text, List<String> options) {}

    static JsonNode decode(ObjectMapper json, String reply) {
        JsonNode data;
        try {
            data = json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(reply);
        } catch (JsonProcessingException e) {
            throw invalid();
        }
        if (data == null || !data.isObject()) throw invalid();
        return data;
    }

    static AnalysisDocument parse(ObjectMapper json, String reply, JsonNode input) {
        JsonNode data = decode(json, reply);
        if (data.has("questions")) {
            if (data.size() != 1 || input.path("round").asInt() >= 2) throw invalid();
            var seen = new HashSet<String>();
            input.path("answers").forEach(a -> seen.add(a.path("question").asText()));
            var questions = new ArrayList<Question>();
            for (var item : array(data, "questions", 1, 3)) {
                String text = text(item.path("text"), 300);
                var options = new ArrayList<String>();
                for (var option : array(item, "options", 2, 3)) options.add(text(option, 120));
                if (!seen.add(text) || new HashSet<>(options).size() != options.size()) throw invalid();
                questions.add(new Question(text, List.copyOf(options)));
            }
            return new AnalysisDocument(data, "Нужны решения владельца · " + questions.size(),
                    null, null, List.copyOf(questions));
        }
        if (data.has("blocked")) {
            if (data.size() != 1) throw invalid();
            return new AnalysisDocument(data, text(data.path("blocked"), 500), null, null, List.of());
        }
        var issue = input.path("issue");
        var sources = input.path("sources");
        var criteria = issue.path("criteria");
        if (!criteria.isArray() || criteria.isEmpty()) throw invalid();
        String goal = text(data.path("goal"), 600);
        var md = new StringBuilder("# Задача №").append(input.path("number").asInt()).append(" · ")
                .append(escape(issue.path("title").asText())).append("\n\n")
                .append(input.path("repository").asText()).append(" · редакция ").append(input.path("revision").asInt())
                .append(" · коммит ").append(sources.path("base").asText()).append("\n\n")
                .append("## Цель\n\n").append(escape(goal)).append("\n\n## Границы\n\n")
                .append(escape(text(data.path("scope"), 900))).append("\n\nЗа пределами задачи — ")
                .append(escape(text(data.path("outside"), 600))).append("\n\n## Основания\n\n");
        var files = new HashSet<String>();
        for (var source : array(data, "references", 2, 10)) {
            String path = text(source.path("file"), 128);
            if (!sources.path("documents").has(path) &&
                    (!sources.path("skills").has(path) || path.equals(ProjectSources.REVIEW_SKILL))) throw invalid();
            files.add(path);
            md.append("- ").append(path).append(" — ").append(escape(text(source.path("rule"), 500))).append("\n");
        }
        if (!files.containsAll(Set.of("docs/GDD.md", "docs/ARCHITECTURE.md"))) throw invalid();
        if (!input.path("answers").isEmpty()) {
            md.append("\n## Решения владельца\n\n");
            for (var decision : input.path("answers")) {
                md.append("- ").append(escape(decision.path("question").asText())).append(" — ")
                        .append(escape(decision.path("answer").asText())).append("\n");
            }
        }

        var steps = array(data, "steps", 1, 8);
        md.append("\n## Порядок работ\n\n");
        int i = 0;
        for (var step : steps) {
            String name = text(step, 350);
            md.append(++i).append(". ").append(escape(name)).append("\n");
        }
        md.append("\n## План приёмки\n\n| № | Критерий | Шаг | Проверка | Ожидаемый результат |\n")
                .append("|---|---|---|---|---|\n");
        var covered = new HashSet<Integer>();
        for (var check : array(data, "checks", criteria.size(), criteria.size())) {
            int number = index(check.path("n"), criteria.size());
            int step = index(check.path("step"), steps.size());
            if (!covered.add(number)) throw invalid();
            String criterion = criteria.get(number - 1).path("text").asText();
            md.append("| ").append(number).append(" | ").append(escape(criterion)).append(" | ").append(step)
                    .append(" | ").append(escape(text(check.path("test"), 450))).append(" | ")
                    .append(escape(text(check.path("expected"), 450))).append(" |\n");
        }
        md.append("\n## Риски и ограничения\n\n");
        for (var risk : array(data, "risks", 1, 6)) md.append("- ").append(escape(text(risk, 450))).append("\n");
        String graph = diagram(data, criteria);
        md.append("\n## Связь шагов с критериями\n\n").append("~~~mermaid\n").append(graph).append("~~~\n");
        return new AnalysisDocument(data, goal, md.toString(), graph, List.of());
    }

    static JsonNode array(JsonNode parent, String key, int min, int max) {
        var a = parent.path(key);
        if (!a.isArray() || a.size() < min || a.size() > max) throw invalid();
        return a;
    }

    static int index(JsonNode n, int size) {
        if (!n.isInt() || n.intValue() < 1 || n.intValue() > size) throw invalid();
        return n.intValue();
    }

    static String text(JsonNode n, int limit) {
        if (!n.isTextual() || n.asText().isBlank() || n.asText().length() > limit || n.asText().indexOf(0) >= 0) {
            throw invalid();
        }
        String text = ProjectCommands.clean(n.asText(), limit);
        if (text.isEmpty()) throw invalid();
        return text;
    }

    static String diagram(JsonNode report, JsonNode criteria) {
        var graph = new StringBuilder("flowchart TD\n");
        int i = 0;
        for (var step : report.path("steps")) {
            graph.append("    S").append(++i).append("[\"").append(i).append(". ")
                    .append(label(step.asText())).append("\"]\n");
            if (i > 1) graph.append("    S").append(i - 1).append(" --> S").append(i).append("\n");
        }
        for (var check : report.path("checks")) {
            int n = check.path("n").asInt();
            graph.append("    S").append(check.path("step").asInt()).append(" -.-> K").append(n)
                    .append("[\"К").append(n).append(" · ")
                    .append(label(criteria.path(n - 1).path("text").asText())).append("\"]\n");
        }
        return graph.toString();
    }

    // Only application-created line breaks and edge syntax may reach the Mermaid parser.
    private static String label(String value) {
        String plain = value.replaceAll("[^\\p{L}\\p{N} .,+×#%/()—–:!?_-]", " ")
                .replaceAll("%{2,}", "%").replaceAll(" +", " ").strip();
        var out = new StringBuilder();
        int column = 0;
        for (var word : plain.split(" ")) {
            if (column > 0 && column + 1 + word.length() > 44) {
                out.append("<br/>");
                column = 0;
            }
            if (column > 0) { out.append(" "); column++; }
            out.append(word);
            column += word.length();
        }
        return plain.isBlank() ? "См. документ" : out.toString();
    }

    static String escape(String text) {
        return ProjectCommands.clean(text, 24000).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replaceAll("([\\\\|*_~#\\[\\]`])", "\\\\$1");
    }

    static ContractException invalid() {
        return new ContractException(new ErrorInfo(ErrorCode.LLM_PROTOCOL_ERROR, "Invalid project analysis", false));
    }
}
