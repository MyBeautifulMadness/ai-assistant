package com.aiassistant.context;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.llm.Message;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.contracts.memory.StoredMessage;
import com.aiassistant.contracts.tool.ToolResult;
import com.aiassistant.contracts.tool.ToolStatus;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;
import java.util.function.ToIntFunction;

/** Bound the serialized messages seen by the model. Never modify the stored tool output. */
@Component
final class ToolResultLimiter {
    private static final int MIN_PREVIEW = 768;
    private final ObjectMapper json;
    private final int limit;

    ToolResultLimiter(ObjectMapper json, @Value("${assistant.context.tool-result-limit:4096}") int limit) {
        if (limit != 0 && (limit < 1024 || limit > 65536)) {
            throw new IllegalArgumentException("Tool result limit must be zero or between 1024 and 65536");
        }
        this.json = json;
        this.limit = limit;
    }

    record Preview(Message message, int saved) {}

    Map<Long, Preview> previews(List<StoredMessage> rows, int inputLimit, int readerOverhead) {
        if (limit == 0) return Map.of();
        var outputs = rows.stream().filter(row -> row.getMessage().getRole() == Role.TOOL).toList();
        var sizes = outputs.stream().mapToInt(row -> cost(row.getMessage())).toArray();
        // Keep a minimum per tool for protocol fields and error details, then favour recent results.
        long extra = inputLimit / 3;
        for (int size : sizes) extra -= Math.min(size, MIN_PREVIEW);
        var previews = new HashMap<Long, Preview>();
        for (int i = outputs.size() - 1; i >= 0; i--) {
            int cap = (int) Math.min(limit, MIN_PREVIEW + Math.max(0, extra));
            // A new page must be readable even if older results filled the shared allowance.
            if (i == outputs.size() - 1) cap = Math.max(cap, pageLimit());
            var row = outputs.get(i);
            int size = sizes[i];
            if (size > cap) {
                // Pay for the added schema once, even if a result just barely crosses the limit.
                if (previews.isEmpty()) cap = Math.min(cap, Math.max(MIN_PREVIEW, size - readerOverhead));
                Message preview = shorten(row, cap);
                int reduced = cost(preview);
                if (reduced < size) {
                    previews.put(row.getSequence(), new Preview(preview, size - reduced));
                    size = reduced;
                }
            }
            extra -= Math.max(0, size - MIN_PREVIEW);
        }
        return previews;
    }

    private Message shorten(StoredMessage row, int cap) {
        Message source = row.getMessage();
        JsonNode original;
        try {
            original = json.readTree(source.getContent());
        } catch (JsonProcessingException e) {
            original = json.missingNode();
        }
        if (original == null) original = json.missingNode();
        var body = original.path("data");
        var root = json.createObjectNode().put("status", original.path("status").asText().equals("SUCCESS") ? "SUCCESS" : "ERROR")
                .put("truncated", true);
        var data = root.putObject("data").put("result", row.getSequence())
                .put("sourceTruncated", original.path("truncated").asBoolean());
        if (original.path("error").isObject()) {
            var error = original.path("error");
            root.putObject("error").put("code", first(error.path("code").asText(), 48))
                    .put("retryable", error.path("retryable").asBoolean())
                    .put("message", first(error.path("message").asText(), 100));
        }
        for (String key : List.of("exitCode", "timedOut", "outputTruncated", "startLine", "endLine", "totalLines")) {
            JsonNode field = body.path(key);
            if (field.isBoolean() || field.isNull() || field.isIntegralNumber() && field.canConvertToLong()) {
                data.set(key, field);
            }
        }
        if (body.path("path").isTextual() && body.path("path").asText().length() <= 100) {
            data.set("path", body.path("path"));
        }
        boolean shell = body.path("stdout").isTextual() && body.path("stderr").isTextual();
        String content = shell ? "" : previewText(body, source.getContent());
        String stdout = body.path("stdout").asText("");
        String stderr = body.path("stderr").asText("");
        if (cost(message(root, source.getToolCallId())) > cap) {
            data.remove("path");
            if (root.get("error") instanceof ObjectNode error) error.remove("message");
        }
        Message preview = fit(cap, cap, length -> {
            ObjectNode copy = root.deepCopy();
            ObjectNode view = (ObjectNode) copy.get("data");
            if (shell) {
                int err = Math.min(stderr.length(), Math.max(length / 2, length - stdout.length()));
                edges(view, "stderr", stderr, err);
                edges(view, "stdout", stdout, length - err);
            } else {
                edges(view, "preview", content, length);
            }
            return message(copy, source.getToolCallId());
        }, this::cost);
        if (cost(preview) > limit) {
            throw new ContractException(new ErrorInfo(ErrorCode.CONTEXT_OVERFLOW,
                    "Tool call identifier or metadata exceeds the configured tool result limit", false));
        }
        return preview;
    }

    private static String previewText(JsonNode data, String source) {
        if (data.isMissingNode() || data.isNull()) return source;
        if (data.path("content").isTextual()) return data.get("content").asText();
        return data.toString();
    }

    private static void edges(ObjectNode view, String name, String text, int length) {
        if (length == 0 || text.isEmpty()) return;
        if (text.length() <= length) {
            view.put(name, text);
            return;
        }
        int start = text.length() - length / 2;
        if (start < text.length() && Character.isLowSurrogate(text.charAt(start))) start++;
        view.put(name, first(text, length - length / 2) + "\n[…]\n" + text.substring(start));
    }

    private static String first(String text, int length) {
        if (text.length() <= length) return text;
        int end = length > 0 && Character.isHighSurrogate(text.charAt(length - 1)) ? length - 1 : length;
        return text.substring(0, end);
    }

    private int pageLimit() {
        return Math.min(limit, 2048);
    }

    ToolResult page(String content, long result, int offset, String find, String callId) {
        int total = content.codePointCount(0, content.length());
        if (limit == 0 || offset < 0 || offset > total || find.codePointCount(0, find.length()) > 256) {
            throw new ContractException(new ErrorInfo(ErrorCode.INVALID_ARGUMENT, "Invalid offset or search text", false));
        }
        int from = content.offsetByCodePoints(0, offset);
        if (!find.isEmpty()) {
            int match = content.indexOf(find, from);
            if (match < 0) {
                return new ToolResult(ToolStatus.SUCCESS, json.createObjectNode().put("result", result)
                        .put("found", false).put("total", total), null, false);
            }
            from = match;
        }
        int start = content.codePointCount(0, from);
        int index = from;
        int cap = pageLimit();
        ToolResult page = fit(Math.min(total - start, cap), cap, length -> {
            int end = content.offsetByCodePoints(index, length);
            var data = json.createObjectNode().put("result", result).put("offset", start)
                    .put("total", total).put("text", content.substring(index, end));
            if (start + length < total) data.put("nextOffset", start + length);
            return new ToolResult(ToolStatus.SUCCESS, data, null, start > 0 || end < content.length());
        }, value -> cost(message(value, callId)));
        if (start < total && page.getData().path("text").asText().isEmpty()) {
            throw new ContractException(new ErrorInfo(ErrorCode.OUTPUT_LIMIT, "Cannot fit a result page", false));
        }
        return page;
    }

    // Escaping, Unicode and repeated JSON encoding all affect the actual space in a prompt.
    private static <T> T fit(int high, int cap, IntFunction<T> make, ToIntFunction<T> measure) {
        int low = 0;
        while (low < high) {
            int mid = (low + high + 1) / 2;
            if (measure.applyAsInt(make.apply(mid)) <= cap) low = mid;
            else high = mid - 1;
        }
        return make.apply(low);
    }

    private Message message(Object payload, String callId) {
        return new Message(Role.TOOL, encode(payload), List.of(), callId);
    }

    int cost(Message message) {
        return encode(message).getBytes(StandardCharsets.UTF_8).length + 16 + 48 * message.getToolCalls().size();
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new ContractException(new ErrorInfo(ErrorCode.INTERNAL_ERROR, "Cannot serialize context", false));
        }
    }
}
