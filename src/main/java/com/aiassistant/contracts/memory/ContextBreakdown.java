package com.aiassistant.contracts.memory;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/** Components of the context manager's conservative input estimate. No message content. */
public record ContextBreakdown(int windowTokens, int reservedOutputTokens, int thresholdPercent,
        int instructions, int toolDefinitions, int history, int toolResults, int memory,
        int summary, int framing, int compactionRounds, long initialInput, int limitedResults, long originalToolResults,
        Selection selection) {

    public record Selection(boolean enabled, int available, List<String> sent, int fullDefinitionTokens) {
        public Selection {
            sent = List.copyOf(sent);
        }
    }

    @JsonProperty
    public Integer savedToolDefinitionTokens() {
        return selection == null ? null : selection.fullDefinitionTokens() - toolDefinitions;
    }

    @JsonProperty
    public long savedToolResultTokens() {
        return originalToolResults - toolResults;
    }

    @JsonProperty
    public int estimatedInput() {
        return instructions + toolDefinitions + history + toolResults + memory + summary + framing;
    }

    @JsonProperty
    public int inputLimit() {
        return windowTokens - reservedOutputTokens;
    }

    @JsonProperty
    public int thresholdTokens() {
        return (int) ((long) inputLimit() * thresholdPercent / 100);
    }
}
