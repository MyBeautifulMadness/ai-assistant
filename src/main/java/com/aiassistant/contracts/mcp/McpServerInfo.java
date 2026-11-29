package com.aiassistant.contracts.mcp;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Objects;

public final class McpServerInfo {
    private final String serverId;
    private final String protocolVersion;
    private final String name;
    private final String version;

    @JsonCreator
    public McpServerInfo(@JsonProperty("serverId") String serverId,
            @JsonProperty("protocolVersion") String protocolVersion,
            @JsonProperty("name") String name,
            @JsonProperty("version") String version) {
        this.serverId = Objects.requireNonNull(serverId, "serverId");
        this.protocolVersion = Objects.requireNonNull(protocolVersion, "protocolVersion");
        this.name = Objects.requireNonNull(name, "name");
        this.version = Objects.requireNonNull(version, "version");
    }

    public String getServerId() {
        return serverId;
    }

    public String getProtocolVersion() {
        return protocolVersion;
    }

    public String getName() {
        return name;
    }

    public String getVersion() {
        return version;
    }
}
