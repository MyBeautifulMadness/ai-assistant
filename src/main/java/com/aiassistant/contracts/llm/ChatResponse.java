package com.aiassistant.contracts.llm;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Objects;

public final class ChatResponse {
    private final Message message;
    private final FinishReason finishReason;
    private final TokenUsage usage;
    private final String model;

    @JsonCreator
    public ChatResponse(@JsonProperty("message") Message message,
            @JsonProperty("finishReason") FinishReason finishReason,
            @JsonProperty("usage") TokenUsage usage,
            @JsonProperty("model") String model) {
        this.message = Objects.requireNonNull(message, "message");
        this.finishReason = Objects.requireNonNull(finishReason, "finishReason");
        this.usage = usage;
        this.model = Objects.requireNonNull(model, "model");
    }

    public Message getMessage() {
        return message;
    }

    public FinishReason getFinishReason() {
        return finishReason;
    }

    public TokenUsage getUsage() {
        return usage;
    }

    public String getModel() {
        return model;
    }
}
