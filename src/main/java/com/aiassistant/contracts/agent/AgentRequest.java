package com.aiassistant.contracts.agent;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Objects;
import com.aiassistant.contracts.common.ExecutionContext;

public final class AgentRequest {
    private final ExecutionContext context;
    private final String text;

    @JsonCreator
    public AgentRequest(@JsonProperty("context") ExecutionContext context,
            @JsonProperty("text") String text) {
        this.context = Objects.requireNonNull(context, "context");
        this.text = Objects.requireNonNull(text, "text");
    }

    public ExecutionContext getContext() {
        return context;
    }

    public String getText() {
        return text;
    }
}
