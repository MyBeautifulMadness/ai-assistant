package com.aiassistant.interfaces.api.dto;

import java.util.UUID;
import java.time.Instant;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.contracts.common.ErrorInfo;

public final class SubmitTaskBody {
    private final String text;
    @JsonCreator
    public SubmitTaskBody(@JsonProperty("text") String text) {
        this.text = text;
    }
    public String getText() { return text; }
}
