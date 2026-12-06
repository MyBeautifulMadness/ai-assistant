package com.aiassistant.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

// Small stdio peer for integration tests, with deterministic success and failure responses.
public class DemoMcpServer {
    public static void main(String[] args) throws Exception {
        var json = new ObjectMapper();
        var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        boolean initialized = false;
        for (String line; (line = input.readLine()) != null;) {
            var request = json.readTree(line);
            var response = json.createObjectNode().put("jsonrpc", "2.0");
            response.set("id", request.get("id"));
            var result = response.putObject("result");
            switch (request.path("method").asText()) {
                case "initialize" -> {
                    if (!"2025-03-26".equals(request.at("/params/protocolVersion").asText())) return;
                    result.put("protocolVersion", args[0].equals("version") ? "other" : "2025-03-26");
                    result.putObject("serverInfo").put("name", "demo").put("version", "1");
                    if (!args[0].equals("capability")) result.putObject("capabilities").putObject("tools");
                    System.err.println("demo ready");
                }
                case "notifications/initialized" -> { initialized = true; continue; }
                case "tools/list" -> {
                    if (!initialized) return;
                    boolean next = request.at("/params/cursor").asText().equals("more");
                    boolean agentErrors = args[0].equals("agent-errors");
                    var tool = result.putArray("tools").addObject().put("name", next ? "echo" : agentErrors ? "fail" : "about");
                    tool.putObject("inputSchema").put("type", "object");
                    if (!next || args[0].equals("cycle")) result.put("nextCursor", "more");
                }
                case "tools/call" -> {
                    String name = request.at("/params/name").asText();
                    if (name.equals("wait")) Thread.sleep(30000);
                    if (name.equals("disconnect")) return;
                    if (name.equals("malformed")) { System.out.println("broken"); continue; }
                    if (name.equals("wrong-id")) response.put("id", -10);
                    if (name.equals("rejected")) {
                        response.remove("result");
                        response.putObject("error").put("code", -32602).put("message", "Invalid params");
                    } else {
                        result.put("isError", name.equals("fail"));
                        result.putArray("content").addObject().put("type", "text")
                            .put("text", request.at("/params/arguments/text").asText());
                    }
                }
                default -> { return; }
            }
            System.out.write(json.writeValueAsBytes(response));
            System.out.write(10);
            System.out.flush();
        }
    }
}
