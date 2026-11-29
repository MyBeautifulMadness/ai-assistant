package com.aiassistant.contracts.system;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Duration;
import java.util.Objects;

public final class ExecutionRequest {
    private final Platform platform;
    private final ShellType shell;
    private final String command;
    private final String cwd;
    private final Duration timeout;

    @JsonCreator
    public ExecutionRequest(@JsonProperty("platform") Platform platform,
            @JsonProperty("shell") ShellType shell,
            @JsonProperty("command") String command,
            @JsonProperty("cwd") String cwd,
            @JsonProperty("timeout") Duration timeout) {
        this.platform = Objects.requireNonNull(platform, "platform");
        this.shell = Objects.requireNonNull(shell, "shell");
        this.command = Objects.requireNonNull(command, "command");
        this.cwd = Objects.requireNonNull(cwd, "cwd");
        this.timeout = Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative() || timeout.isZero()) throw new IllegalArgumentException("Invalid timeout");
    }

    public Platform getPlatform() {
        return platform;
    }

    public ShellType getShell() {
        return shell;
    }

    public String getCommand() {
        return command;
    }

    public String getCwd() {
        return cwd;
    }

    public Duration getTimeout() {
        return timeout;
    }
}
