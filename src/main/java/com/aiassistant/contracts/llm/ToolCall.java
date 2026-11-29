package com.aiassistant.contracts.llm;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Objects;

public final class ToolCall {
    private final String id;
    private final String name;
    private final String arguments;

    @JsonCreator
    public ToolCall(@JsonProperty("id") String id,
            @JsonProperty("name") String name,
            @JsonProperty("arguments") String arguments) {
        this.id = Objects.requireNonNull(id, "id");
        this.name = Objects.requireNonNull(name, "name");
        this.arguments = Objects.requireNonNull(arguments, "arguments");
    }

    public String getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getArguments() {
        return arguments;
    }
}
