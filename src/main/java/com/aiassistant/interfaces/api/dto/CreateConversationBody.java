package com.aiassistant.interfaces.api.dto;

import java.util.UUID;
import java.time.Instant;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.contracts.common.ErrorInfo;

public final class CreateConversationBody {
    private final String title;
    @JsonCreator
    public CreateConversationBody(@JsonProperty("title") String title) {
        this.title = title;
    }
    public String getTitle() { return title; }
}
