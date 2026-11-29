package com.aiassistant.contracts.common;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Objects;

public final class ErrorInfo {
    private final ErrorCode code;
    private final String message;
    private final boolean retryable;

    @JsonCreator
    public ErrorInfo(@JsonProperty("code") ErrorCode code,
            @JsonProperty("message") String message,
            @JsonProperty("retryable") boolean retryable) {
        this.code = Objects.requireNonNull(code, "code");
        this.message = Objects.requireNonNull(message, "message");
        this.retryable = retryable;
    }

    public ErrorCode getCode() {
        return code;
    }

    public String getMessage() {
        return message;
    }

    public boolean isRetryable() {
        return retryable;
    }
}
