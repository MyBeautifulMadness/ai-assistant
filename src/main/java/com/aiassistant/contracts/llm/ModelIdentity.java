package com.aiassistant.contracts.llm;

import java.time.Instant;

@FunctionalInterface
public interface ModelIdentity {
    String instruction(Instant deadline);

    record Snapshot(String instruction, String primary, boolean routed) {}

    default Snapshot snapshot(Instant deadline) {
        return new Snapshot(instruction(deadline), "", false);
    }
}
