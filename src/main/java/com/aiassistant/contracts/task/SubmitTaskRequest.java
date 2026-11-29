package com.aiassistant.contracts.task;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Objects;
import java.util.UUID;

public final class SubmitTaskRequest {
    private final UUID conversationId;
    private final String text;
    private final Channel source;
    private final String idempotencyKey;

    @JsonCreator
    public SubmitTaskRequest(@JsonProperty("conversationId") UUID conversationId,
            @JsonProperty("text") String text,
            @JsonProperty("source") Channel source,
            @JsonProperty("idempotencyKey") String idempotencyKey) {
        this.conversationId = Objects.requireNonNull(conversationId, "conversationId");
        this.text = Objects.requireNonNull(text, "text");
        this.source = Objects.requireNonNull(source, "source");
        this.idempotencyKey = Objects.requireNonNull(idempotencyKey, "idempotencyKey");
        if (text.isBlank() || text.length() > 16000 || idempotencyKey.isBlank()) throw new IllegalArgumentException("Invalid task request");
    }

    public UUID getConversationId() {
        return conversationId;
    }

    public String getText() {
        return text;
    }

    public Channel getSource() {
        return source;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }
}
