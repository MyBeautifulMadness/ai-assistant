package com.aiassistant.contracts.common;

import java.util.Objects;

public class ContractException extends RuntimeException {
    private final ErrorInfo error;
    public ContractException(ErrorInfo error) { this(error, null); }
    public ContractException(ErrorInfo error, Throwable cause) {
        super(Objects.requireNonNull(error, "error").getMessage(), cause);
        this.error = error;
    }
    public ErrorInfo getError() { return error; }
}
