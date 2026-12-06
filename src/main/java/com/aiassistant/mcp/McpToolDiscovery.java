package com.aiassistant.mcp;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.mcp.McpClient;
import com.aiassistant.contracts.mcp.McpToolDefinition;
import com.aiassistant.contracts.tool.ToolRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;

record McpToolDiscovery(McpClient client, ToolRegistry registry) implements SmartInitializingSingleton {
    private static final Logger LOG = LoggerFactory.getLogger(McpToolDiscovery.class);

    @Override
    public void afterSingletonsInstantiated() {
        try {
            String server = client.initialize().getServerId();
            var tools = client.listTools().stream().sorted(Comparator.comparing(McpToolDefinition::getName)).toList();
            for (var tool : tools) register(server, tool);
        } catch (ContractException e) {
            LOG.warn("MCP discovery unavailable ({})", e.getError().getCode());
        }
    }

    private void register(String server, McpToolDefinition tool) {
        String raw = "mcp_" + server + "_" + tool.getName();
        String base = raw.replaceAll("[^A-Za-z0-9_-]", "_");
        int suffix = 0;
        String name = base.equals(raw) && base.length() <= 64 ? base : withSuffix(base, server, tool.getName(), suffix++);
        try {
            while (true) {
                try {
                    registry.register(new McpToolAdapter(client, name, tool));
                    return;
                } catch (ContractException e) {
                    if (e.getError().getCode() != ErrorCode.CONFLICT) throw e;
                    name = withSuffix(base, server, tool.getName(), suffix++);
                }
            }
        } catch (ContractException e) {
            LOG.warn("Skipping MCP tool {} ({})", name, e.getError().getCode());
        }
    }

    private static String withSuffix(String base, String server, String remote, int suffix) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest((suffix + ":" + server.length() + ":" + server + remote)
                .getBytes(StandardCharsets.UTF_8));
            return base.substring(0, Math.min(47, base.length())) + "_" + HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
