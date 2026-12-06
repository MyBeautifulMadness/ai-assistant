package com.aiassistant.mcp;

import com.aiassistant.contracts.mcp.McpClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.List;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "assistant.mcp.server-id")
@EnableConfigurationProperties(McpConfiguration.Settings.class)
class McpConfiguration {
    @ConfigurationProperties("assistant.mcp")
    record Settings(String serverId, List<String> command, Duration timeout) {}

    @Bean
    McpToolDiscovery mcpToolDiscovery(McpClient client, com.aiassistant.contracts.tool.ToolRegistry registry) {
        return new McpToolDiscovery(client, registry);
    }

    @Bean(destroyMethod = "close")
    McpClient mcpClient(Settings settings, ObjectMapper mapper) {
        return new StdioMcpClient(mapper, settings.serverId(), settings.command(),
            settings.timeout() == null ? Duration.ofSeconds(10) : settings.timeout());
    }
}
