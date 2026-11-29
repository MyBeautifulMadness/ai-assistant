package com.aiassistant.contracts.system;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Objects;

public final class ExecutionResult {
    private final Integer exitCode;
    private final String stdout;
    private final String stderr;
    private final boolean timedOut;
    private final boolean outputTruncated;
    private final long durationMs;

    @JsonCreator
    public ExecutionResult(@JsonProperty("exitCode") Integer exitCode,
            @JsonProperty("stdout") String stdout,
            @JsonProperty("stderr") String stderr,
            @JsonProperty("timedOut") boolean timedOut,
            @JsonProperty("outputTruncated") boolean outputTruncated,
            @JsonProperty("durationMs") long durationMs) {
        this.exitCode = exitCode;
        this.stdout = Objects.requireNonNull(stdout, "stdout");
        this.stderr = Objects.requireNonNull(stderr, "stderr");
        this.timedOut = timedOut;
        this.outputTruncated = outputTruncated;
        this.durationMs = durationMs;
    }

    public Integer getExitCode() {
        return exitCode;
    }

    public String getStdout() {
        return stdout;
    }

    public String getStderr() {
        return stderr;
    }

    public boolean isTimedOut() {
        return timedOut;
    }

    public boolean isOutputTruncated() {
        return outputTruncated;
    }

    public long getDurationMs() {
        return durationMs;
    }
}
