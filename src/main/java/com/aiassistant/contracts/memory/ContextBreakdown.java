package com.aiassistant.contracts.memory;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.List;

/** Components are measured before calibration. Legacy rows have no calibration. No message content. */
public record ContextBreakdown(int windowTokens, int reservedOutputTokens, int thresholdPercent,
        int instructions, int toolDefinitions, int history, int toolResults, int memory,
        int summary, int framing, int compactionRounds, long initialInput, int limitedResults, long originalToolResults,
        Selection selection, Calibration calibration) {

    public record Calibration(int permille, int samples, int marginPercent, int offsetTokens, @JsonIgnore String profile) {
        public static final Calibration COLD = new Calibration(1000, 0, 8, 0, null);

        public long forecast(long raw) {
            // Only historical measurements (V021) use a multiplier.
            if (profile == null) return Math.ceilDiv(raw * permille, 1000);
            return raw + Math.clamp((long) offsetTokens, -(raw / 10), raw / 4);
        }

        public long guarded(long raw) {
            return Math.ceilDiv(forecast(raw) * (100 + marginPercent), 100);
        }
    }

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
    public int rawInput() {
        return instructions + toolDefinitions + history + toolResults + memory + summary + framing;
    }

    @JsonProperty
    public int estimatedInput() {
        return calibration == null ? rawInput() : Math.toIntExact(calibration.forecast(rawInput()));
    }

    @JsonProperty
    public int guardedInput() {
        return calibration == null ? rawInput() : Math.toIntExact(calibration.guarded(rawInput()));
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
