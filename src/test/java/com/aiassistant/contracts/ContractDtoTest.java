package com.aiassistant.contracts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import com.aiassistant.contracts.common.*;
import com.aiassistant.contracts.llm.*;
import com.aiassistant.contracts.tool.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ContractDtoTest {
    @Test void validatesPage() {
        assertThrows(IllegalArgumentException.class, () -> new PageRequest(-1, 10));
        assertThrows(IllegalArgumentException.class, () -> new PageRequest(0, 101));
    }
    @Test void messageKeepsOriginalToolId() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Message input = new Message(Role.ASSISTANT, null, List.of(new ToolCall("call_42", "read_file", "{}")), null);
        Message roundTrip = mapper.readValue(mapper.writeValueAsString(input), Message.class);
        assertEquals("call_42", roundTrip.getToolCalls().getFirst().getId());
        assertThrows(IllegalArgumentException.class, () -> new Message(Role.TOOL, "{}", List.of(), null));
    }
    @Test void jsonIsDefensivelyCopied() {
        ObjectNode schema = new ObjectMapper().createObjectNode().put("type", "object");
        ToolDefinition def = new ToolDefinition("example", "example", schema);
        schema.put("type", "array");
        ((ObjectNode) def.getParameters()).put("type", "string");
        assertEquals("object", def.getParameters().get("type").asText());
    }
    @Test void resultRequiresErrorOnFailure() {
        assertThrows(IllegalArgumentException.class, () -> new ToolResult(ToolStatus.ERROR, null, null, false));
    }
}
