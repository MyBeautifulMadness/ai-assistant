package com.aiassistant.interfaces.api.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;

public final class SubmitTaskBody {
    private final String text;
    public SubmitTaskBody(String text) {
        this.text = text;
    }

    @JsonCreator
    static SubmitTaskBody fromJson(@JsonProperty("text") JsonNode text) {
        if (text == null || !text.isTextual()) {
            throw new IllegalArgumentException("Task text must be a string");
        }
        return new SubmitTaskBody(text.textValue());
    }
    public String getText() { return text; }

    @JsonAnySetter
    void unexpectedField(String name, Object value) {
        throw new IllegalArgumentException("Unexpected task property");
    }
}
