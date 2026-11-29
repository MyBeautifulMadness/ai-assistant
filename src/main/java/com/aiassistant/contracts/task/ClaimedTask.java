package com.aiassistant.contracts.task;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Objects;
import com.aiassistant.contracts.agent.AgentRequest;

public final class ClaimedTask {
    private final AgentRequest request;
    private final Channel source;

    @JsonCreator
    public ClaimedTask(@JsonProperty("request") AgentRequest request,
            @JsonProperty("source") Channel source) {
        this.request = Objects.requireNonNull(request, "request");
        this.source = Objects.requireNonNull(source, "source");
    }

    public AgentRequest getRequest() {
        return request;
    }

    public Channel getSource() {
        return source;
    }
}
