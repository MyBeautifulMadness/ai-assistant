package com.aiassistant.contracts.system;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Objects;

public final class SkillDescriptor {
    private final String name;
    private final String description;
    private final String path;

    @JsonCreator
    public SkillDescriptor(@JsonProperty("name") String name,
            @JsonProperty("description") String description,
            @JsonProperty("path") String path) {
        this.name = Objects.requireNonNull(name, "name");
        this.description = Objects.requireNonNull(description, "description");
        this.path = Objects.requireNonNull(path, "path");
    }

    public String getName() {
        return name;
    }

    public String getDescription() {
        return description;
    }

    public String getPath() {
        return path;
    }
}
