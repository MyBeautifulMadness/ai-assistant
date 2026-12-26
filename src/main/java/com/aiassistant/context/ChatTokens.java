package com.aiassistant.context;

import com.aiassistant.budget.PlanRouting;
import com.aiassistant.contracts.llm.Message;
import com.aiassistant.contracts.tool.ToolDefinition;
import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingType;

import java.util.List;

/** Local approximation of the model's text, independent of JSON escaping on the HTTP transport. */
public final class ChatTokens {
    private static final Encoding ENCODING = Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.O200K_BASE);
    private static final int CHUNK = 2048;

    private ChatTokens() {}

    static int text(String text) {
        if (text == null) return 0;
        // Bound BPE work for long unbroken tool output. Never split a surrogate pair.
        int count = 0;
        for (int start = 0; start < text.length();) {
            int end = Math.min(text.length(), start + CHUNK);
            if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
            count += ENCODING.countTokensOrdinary(text.substring(start, end));
            start = end;
        }
        return count;
    }

    // Chat role delimiters and function wrappers are estimates, not provider usage counters.
    public static int framing(boolean routed) {
        return 3 + (routed ? 4 + Math.max(text(PlanRouting.identity(false)), text(PlanRouting.identity(true))) : 0);
    }

    public static int message(Message message) {
        int tokens = message.getContent() == null ? 0 : 4 + text(message.getContent());
        if (message.getToolCallId() != null) tokens += 4 + text(message.getToolCallId());
        for (var call : message.getToolCalls()) {
            tokens += 10 + text(call.getId()) + text(call.getName()) + text(call.getArguments());
        }
        return tokens;
    }

    public static int definitions(List<ToolDefinition> tools, boolean subscription) {
        if (subscription) return ToolSchemaTokens.estimate(tools);
        if (tools.isEmpty()) return 0;
        int tokens = 12;
        for (var tool : tools) {
            tokens += 10 + text(tool.getName()) + text(tool.getDescription()) + text(tool.getParameters().toString());
        }
        return tokens;
    }
}
