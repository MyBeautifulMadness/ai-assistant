package com.aiassistant.mcp;

import com.aiassistant.contracts.mcp.McpClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.List;

@Configuration(proxyBeanMethods = false)
@Conditional(McpConfiguration.Configured.class)
@EnableConfigurationProperties(McpConfiguration.Settings.class)
class McpConfiguration {
    static class Configured implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            var env = context.getEnvironment();
            return env.containsProperty("assistant.mcp.server-id")
                || StringUtils.hasText(env.getProperty("GITHUB_MCP_TOKEN"));
        }
    }

    @ConfigurationProperties("assistant.mcp")
    record Settings(String serverId, List<String> command, Duration timeout) {}

    @Bean
    McpToolDiscovery mcpToolDiscovery(McpClient client, com.aiassistant.contracts.tool.ToolRegistry registry) {
        return new McpToolDiscovery(client, registry);
    }

    @Bean(destroyMethod = "close")
    McpClient mcpClient(Settings settings, ObjectMapper mapper, @Value("${GITHUB_MCP_TOKEN:}") String githubToken) {
        // An explicitly configured command takes precedence and never receives the GitHub token.
        if (settings.serverId() == null) {
            return StdioMcpClient.github(mapper, githubToken,
                settings.timeout() == null ? Duration.ofSeconds(30) : settings.timeout());
        }
        return new StdioMcpClient(mapper, settings.serverId(), settings.command(),
            settings.timeout() == null ? Duration.ofSeconds(10) : settings.timeout());
    }
}
