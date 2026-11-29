package com.aiassistant.contracts.system;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Objects;

public final class InstructionDocument {
    private final String path;
    private final String content;

    @JsonCreator
    public InstructionDocument(@JsonProperty("path") String path,
            @JsonProperty("content") String content) {
        this.path = Objects.requireNonNull(path, "path");
        this.content = Objects.requireNonNull(content, "content");
    }

    public String getPath() {
        return path;
    }

    public String getContent() {
        return content;
    }
}
