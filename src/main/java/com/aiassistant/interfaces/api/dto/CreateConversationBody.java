package com.aiassistant.interfaces.api.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;

public final class CreateConversationBody {
    private final String title;
    public CreateConversationBody(String title) {
        this.title = title;
    }

    @JsonCreator
    static CreateConversationBody fromJson(@JsonProperty("title") JsonNode title) {
        if (title == null || !title.isTextual()) {
            throw new IllegalArgumentException("Conversation title must be a string");
        }
        return new CreateConversationBody(title.textValue());
    }
    public String getTitle() { return title; }

    @JsonAnySetter
    void unexpectedField(String name, Object value) {
        throw new IllegalArgumentException("Unexpected conversation property");
    }
}
