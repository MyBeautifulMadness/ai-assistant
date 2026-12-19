package com.aiassistant.contracts.llm;

import java.time.Instant;

@FunctionalInterface
public interface ModelIdentity {
    String instruction(Instant deadline);
}
