package com.aiassistant.interfaces.api.dto;

import java.util.UUID;
import java.time.Instant;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.contracts.common.ErrorInfo;

public final class ErrorResponse {
    private final ErrorInfo error;
    @JsonCreator
    public ErrorResponse(@JsonProperty("error") ErrorInfo error) {
        this.error = error;
    }
    public ErrorInfo getError() { return error; }
}
