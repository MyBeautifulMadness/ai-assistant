package com.aiassistant.contracts.llm;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Objects;

public final class EmbeddingRequest {
    private final String model;
    private final List<String> inputs;

    @JsonCreator
    public EmbeddingRequest(@JsonProperty("model") String model,
            @JsonProperty("inputs") List<String> inputs) {
        this.model = Objects.requireNonNull(model, "model");
        this.inputs = List.copyOf(Objects.requireNonNull(inputs, "inputs"));
    }

    public String getModel() {
        return model;
    }

    public List<String> getInputs() {
        return inputs;
    }
}
