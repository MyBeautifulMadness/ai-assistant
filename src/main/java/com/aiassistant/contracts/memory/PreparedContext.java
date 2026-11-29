package com.aiassistant.contracts.memory;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Objects;
import com.aiassistant.contracts.llm.Message;

public final class PreparedContext {
    private final List<Message> messages;
    private final int estimatedInputTokens;
    private final boolean compacted;

    @JsonCreator
    public PreparedContext(@JsonProperty("messages") List<Message> messages,
            @JsonProperty("estimatedInputTokens") int estimatedInputTokens,
            @JsonProperty("compacted") boolean compacted) {
        this.messages = List.copyOf(Objects.requireNonNull(messages, "messages"));
        this.estimatedInputTokens = estimatedInputTokens;
        this.compacted = compacted;
    }

    public List<Message> getMessages() {
        return messages;
    }

    public int getEstimatedInputTokens() {
        return estimatedInputTokens;
    }

    public boolean isCompacted() {
        return compacted;
    }
}
