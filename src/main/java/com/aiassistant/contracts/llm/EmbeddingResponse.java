package com.aiassistant.contracts.llm;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Objects;

public final class EmbeddingResponse {
    private final String model;
    private final List<List<Double>> vectors;
    private final TokenUsage usage;

    @JsonCreator
    public EmbeddingResponse(@JsonProperty("model") String model,
            @JsonProperty("vectors") List<List<Double>> vectors,
            @JsonProperty("usage") TokenUsage usage) {
        this.model = Objects.requireNonNull(model, "model");
        this.vectors = Objects.requireNonNull(vectors, "vectors").stream().map(List::copyOf).toList();
        this.usage = usage;
    }

    public String getModel() {
        return model;
    }

    public List<List<Double>> getVectors() {
        return vectors;
    }

    public TokenUsage getUsage() {
        return usage;
    }
}
