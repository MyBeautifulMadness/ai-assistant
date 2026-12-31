package com.aiassistant.gateway;

import com.aiassistant.budget.BudgetController;
import com.aiassistant.budget.PlanRouting;
import com.aiassistant.context.ChatTokens;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.ChatRequest;
import com.aiassistant.contracts.llm.ChatResponse;
import com.aiassistant.contracts.llm.EmbeddingRequest;
import com.aiassistant.contracts.llm.EmbeddingResponse;
import com.aiassistant.contracts.llm.FinishReason;
import com.aiassistant.contracts.llm.LlmClient;
import com.aiassistant.contracts.llm.Message;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.contracts.llm.TokenUsage;
import com.aiassistant.contracts.llm.ToolCall;
import com.aiassistant.contracts.tool.ToolDefinition;
import com.aiassistant.observability.TaskTelemetry;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
public class LiteLlmClient implements LlmClient {
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper json;
    private final String baseUrl;
    private final String apiKey;
    private final int dimensions;
    private final TaskTelemetry telemetry;
    private final BudgetController budget;
    @Value("${assistant.llm.chat-model:assistant-chat}")
    private String chatAlias = "assistant-chat";

    public LiteLlmClient(ObjectMapper json, @Value("${assistant.llm.base-url}") String baseUrl,
            @Value("${assistant.llm.api-key}") String apiKey,
            @Value("${assistant.llm.embedding-dimensions}") int dimensions, TaskTelemetry telemetry,
            BudgetController budget) {
        this.budget = Objects.requireNonNull(budget);
        this.json = json;
        this.telemetry = telemetry;
        this.baseUrl = baseUrl.replaceFirst("/+$", "");
        this.apiKey = apiKey;
        this.dimensions = dimensions;
        URI uri = URI.create(this.baseUrl);
        if (uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null
                || uri.getFragment() != null
                || !List.of("http", "https").contains(uri.getScheme())) {
            throw new IllegalArgumentException("Invalid LiteLLM base URL");
        }
        if (dimensions < 1) {
            throw new IllegalArgumentException("Invalid embedding dimensions");
        }
    }

    // Only the gateway layer may read deployment settings. Never expose the raw response to clients.
    JsonNode deployments(Duration timeout) {
        if (timeout.isNegative() || timeout.isZero()) return MissingNode.getInstance();
        var request = HttpRequest.newBuilder(URI.create(baseUrl + "/v1/model/info"))
                .timeout(timeout).header("Accept", "application/json");
        if (!apiKey.isBlank()) request.header("Authorization", "Bearer " + apiKey);
        try {
            var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                var payload = json.readTree(response.body());
                if (payload != null && payload.path("data").isArray()) {
                    var routes = payload.path("data");
                    budget.observeChatRoutes(ModelInfoService.route(routes, chatAlias),
                            ModelInfoService.route(routes, PlanRouting.SOL_ALIAS));
                    return routes;
                }
            }
        } catch (IOException ignored) {
            // The identity command can show "unknown". Billable requests require a known route.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        return MissingNode.getInstance();
    }

    @Override
    public ChatResponse chat(ChatRequest request, ExecutionContext context) {
        ObjectNode body = json.createObjectNode().put("model", request.getModel())
                .put("max_completion_tokens", request.getMaxOutputTokens()).put("stream", false).put("n", 1);
        var messages = body.putArray("messages");
        request.getMessages().forEach(message -> messages.add(encode(message)));
        if (!request.getTools().isEmpty()) {
            var tools = body.putArray("tools");
            for (ToolDefinition tool : request.getTools()) {
                tools.addObject().put("type", "function").putObject("function")
                        .put("name", tool.getName()).put("description", tool.getDescription())
                        .set("parameters", tool.getParameters());
            }
        }
        Reply reply = post("/v1/chat/completions", body, context, request);
        JsonNode response = reply.body();
        JsonNode choices = response.path("choices");
        if (!choices.isArray() || choices.size() != 1) {
            throw protocolError();
        }
        JsonNode choice = choices.get(0);
        JsonNode message = choice.path("message");
        if (!"assistant".equals(requiredText(message, "role"))) {
            throw protocolError();
        }
        FinishReason finish = switch (requiredText(choice, "finish_reason")) {
            case "stop" -> FinishReason.STOP;
            case "tool_calls" -> FinishReason.TOOL_CALLS;
            case "length" -> FinishReason.LENGTH;
            case "content_filter" -> FinishReason.CONTENT_FILTER;
            default -> FinishReason.OTHER;
        };
        if (finish == FinishReason.CONTENT_FILTER || message.hasNonNull("refusal")) {
            throw failure(ErrorCode.LLM_REJECTED, "Модель отклонила запрос.", false);
        }
        List<ToolCall> calls = decodeCalls(message.path("tool_calls"));
        if (finish == FinishReason.LENGTH && calls.isEmpty() && !message.hasNonNull("content")) {
            throw failure(ErrorCode.OUTPUT_LIMIT, "Шлюз отбросил ответ из-за превышения лимита вывода.", false);
        }
        if ((finish == FinishReason.TOOL_CALLS) != !calls.isEmpty()
                || (!calls.isEmpty() && request.getTools().isEmpty())) {
            throw protocolError();
        }
        JsonNode content = message.path("content");
        if (!content.isTextual() && !content.isNull() && !content.isMissingNode()) {
            throw protocolError();
        }
        try {
            Message decoded = new Message(Role.ASSISTANT, content.textValue(), calls, null);
            return new ChatResponse(decoded, finish, reply.usage(), requiredText(response, "model"));
        } catch (IllegalArgumentException ignored) {
            throw protocolError();
        }
    }

    private ObjectNode encode(Message message) {
        ObjectNode node = json.createObjectNode()
                .put("role", message.getRole().name().toLowerCase(Locale.ROOT))
                .put("content", message.getContent());
        if (message.getToolCallId() != null) {
            node.put("tool_call_id", message.getToolCallId());
        }
        if (!message.getToolCalls().isEmpty()) {
            var calls = node.putArray("tool_calls");
            for (ToolCall call : message.getToolCalls()) {
                calls.addObject().put("id", call.getId()).put("type", "function").putObject("function")
                        .put("name", call.getName()).put("arguments", call.getArguments());
            }
        }
        return node;
    }

    private List<ToolCall> decodeCalls(JsonNode raw) {
        if (raw.isNull() || raw.isMissingNode()) {
            return List.of();
        }
        if (!raw.isArray()) {
            throw protocolError();
        }
        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode call : raw) {
            JsonNode function = call.path("function");
            JsonNode arguments = function.path("arguments");
            if (!"function".equals(requiredText(call, "type")) || !arguments.isTextual()) {
                throw protocolError();
            }
            calls.add(new ToolCall(requiredText(call, "id"), requiredText(function, "name"), arguments.textValue()));
        }
        return calls;
    }

    @Override
    public EmbeddingResponse embed(EmbeddingRequest request, ExecutionContext context) {
        if (request.getInputs().isEmpty()) {
            throw failure(ErrorCode.INVALID_ARGUMENT, "Embedding input list is empty", false);
        }
        ObjectNode body = json.createObjectNode().put("model", request.getModel()).put("encoding_format", "float");
        var inputs = body.putArray("input");
        request.getInputs().forEach(inputs::add);
        Reply reply = post("/v1/embeddings", body, context, null);
        JsonNode response = reply.body();
        JsonNode data = response.path("data");
        if (!data.isArray() || data.size() != request.getInputs().size()) {
            throw protocolError();
        }
        List<List<Double>> vectors = new ArrayList<>(Collections.nCopies(data.size(), null));
        for (JsonNode item : data) {
            JsonNode index = item.path("index");
            JsonNode embedding = item.path("embedding");
            if (!index.isIntegralNumber() || !index.canConvertToInt()
                    || index.intValue() < 0 || index.intValue() >= vectors.size()
                    || vectors.get(index.intValue()) != null || !embedding.isArray()
                    || embedding.size() != dimensions) {
                throw protocolError();
            }
            List<Double> vector = new ArrayList<>(dimensions);
            for (JsonNode value : embedding) {
                if (!value.isNumber() || !Double.isFinite(value.doubleValue())) {
                    throw protocolError();
                }
                vector.add(value.doubleValue());
            }
            vectors.set(index.intValue(), vector);
        }
        return new EmbeddingResponse(requiredText(response, "model"), vectors, reply.usage());
    }

    private record Reply(JsonNode body, TokenUsage usage) {}

    private Reply post(String path, ObjectNode body, ExecutionContext context, ChatRequest request) {
        boolean chat = request != null;
        var purpose = chat ? request.purpose() : null;
        try (var operation = telemetry.start(chat ? "llm.chat" : "llm.embed", SpanKind.CLIENT, context)) {
            String alias = body.path("model").asText();
            operation.field("workload", context.workload().name());
            if (purpose != null) operation.field("task_purpose", purpose.name());
            if (purpose == ChatRequest.Purpose.DEVELOPMENT) developmentSeconds(remainingTime(context));
            try (var hold = reserve(alias, body, context, request)) {
                if (hold.reason() != null) {
                    if (hold.sol()) body.put("model", PlanRouting.SOL_ALIAS);
                    body.put("prompt_cache_key", cacheKey(context, hold.model()));
                    if (purpose == ChatRequest.Purpose.DEVELOPMENT) {
                        int seconds = developmentSeconds(remainingTime(context));
                        body.putObject("extra_body").put("assistant_development_timeout_s", seconds)
                                .put("assistant_patch_format","development_patch_v2");
                        operation.field("generation_timeout_s", seconds);
                    }
                    var identity = json.createObjectNode().put("role", "system").put("content",
                            PlanRouting.identity(hold.sol()));
                    body.withArray("messages").insert(0, identity);
                    operation.field("model_route", hold.model());
                    operation.field("routing_reason", hold.reason());
                    operation.field("estimated_cost_usd", hold.estimated().toPlainString());
                }
                operation.field("model_alias", body.path("model").asText());
                operation.field("budget_max_usd", hold.maximum().toPlainString());
                var payload = exchange(path, body, context, operation, hold);
                // Charge even if the answer later fails tool/format validation or the task expires.
                var usage = usage(payload, chat);
                if (chat) {
                    var details = payload.at("/usage/prompt_tokens_details");
                    boolean reported = details.path("cached_tokens").isIntegralNumber();
                    boolean writeReported = details.path("cache_write_tokens").isIntegralNumber();
                    var breakdown = request.breakdown();
                    hold.recordChat(purpose, breakdown, reported, writeReported);
                    operation.field("cache_read_reported", Boolean.toString(reported));
                    operation.field("cache_write_reported", Boolean.toString(writeReported));
                    if (breakdown != null) {
                        operation.field("context_estimate", breakdown.estimatedInput());
                        operation.field("context_guarded_input", breakdown.guardedInput());
                        if (breakdown.calibration() != null) {
                            operation.field("context_jtokkit_input", breakdown.rawInput());
                            operation.field("calibration_offset_tokens", breakdown.estimatedInput() - breakdown.rawInput());
                            operation.field("context_margin_percent", breakdown.calibration().marginPercent());
                            operation.field("calibration_samples", breakdown.calibration().samples());
                        }
                        operation.field("context_input_limit", breakdown.inputLimit());
                        operation.field("compaction_rounds", breakdown.compactionRounds());
                        operation.field("tool_results_limited", breakdown.limitedResults());
                        operation.field("tool_results_saved_estimate", breakdown.savedToolResultTokens());
                        operation.field("tool_schemas_sent", breakdown.selection().sent().size());
                        operation.field("tool_schemas_saved_estimate", breakdown.savedToolDefinitionTokens().longValue());
                    }
                }
                if (usage != null) {
                    operation.field("budget_cost_usd", hold.settle(usage).toPlainString());
                    operation.field("input_tokens", usage.getInputTokens());
                    operation.field("output_tokens", usage.getOutputTokens());
                    operation.field("cached_tokens", usage.getCachedTokens());
                    operation.field("cache_write_tokens", usage.getCacheWriteTokens());
                } else {
                    operation.field("budget_state", "UNKNOWN");
                }
                remainingTime(context);
                operation.success();
                return new Reply(payload, usage);
            } catch (ContractException failure) {
                operation.failure(failure.getError().getCode());
                throw failure;
            }
        }
    }

    private BudgetController.Hold reserve(String alias, ObjectNode body, ExecutionContext context,
            ChatRequest request) {
        var purpose = request == null ? null : request.purpose();
        Duration remaining = remainingTime(context);
        Duration timeout = remaining.compareTo(Duration.ofSeconds(2)) < 0 ? remaining : Duration.ofSeconds(2);
        var routes = deployments(timeout);
        String primary = ModelInfoService.route(routes, alias);
        int output = body.path("max_completion_tokens").asInt();
        if (purpose != null && primary.startsWith("chatgpt_plan/")) {
            if (PlanRouting.supported(primary, ModelInfoService.route(routes, PlanRouting.SOL_ALIAS))) {
                int forecast = request.breakdown() != null ? request.breakdown().estimatedInput()
                        : ChatTokens.framing(true) + ChatTokens.definitions(request.getTools(), true)
                                + request.getMessages().stream().mapToInt(ChatTokens::message).sum();
                return budget.reservePlan(context, purpose, body.toString().getBytes(StandardCharsets.UTF_8).length,
                        output, forecast);
            }
            // Legacy single-model deployments remain supported. An ambiguous secondary alias must never
            // silently turn an intended Sol request into an expensive call to Astra.
            for (var entry : routes) {
                if (PlanRouting.SOL_ALIAS.equals(entry.path("model_name").asText())) {
                    throw failure(ErrorCode.LLM_UNAVAILABLE, "Проверьте настройку маршрута Sol в LiteLLM.", false);
                }
            }
        }
        return budget.reserve(context, primary, purpose != null, output, body.path("input").size());
    }

    // Both channels and successive tasks share a conversation. Keep raw IDs out of provider requests.
    static String cacheKey(ExecutionContext context, String model) {
        String scope = context.getOwnerId() + ":" + context.getWorkspaceId() + ":" + context.getConversationId() + ":" + model;
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(scope.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static int developmentSeconds(Duration remaining) {
        // Keep time for the HTTP response, GitHub base check, Git ref update and DB commit.
        long seconds = remaining.toSeconds() - 25;
        if (seconds < 1) throw deadlineExceeded();
        return (int) Math.min(240, seconds);
    }

    private JsonNode exchange(String path, ObjectNode body, ExecutionContext context, TaskTelemetry.Operation operation,
            BudgetController.Hold hold) {
        Duration remaining = remainingTime(context);
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(remaining).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        if (!apiKey.isBlank()) {
            builder.header("Authorization", "Bearer " + apiKey);
        }
        W3CTraceContextPropagator.getInstance().inject(Context.current(), builder, HttpRequest.Builder::header);
        var pending = http.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> response;
        try {
            response = pending.get(remainingTime(context).toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException ignored) {
            throw deadlineExceeded();
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
            throw failure(ErrorCode.INTERRUPTED, "LiteLLM request interrupted", false);
        } catch (ExecutionException error) {
            if (error.getCause() instanceof java.net.http.HttpTimeoutException) {
                throw failure(ErrorCode.TIMEOUT, "Истекло время ожидания шлюза.", false);
            }
            remainingTime(context);
            throw failure(ErrorCode.LLM_UNAVAILABLE, "LiteLLM request failed", true);
        } finally {
            if (!pending.isDone()) {
                pending.cancel(true);
            }
        }
        int status = response.statusCode();
        operation.field("http_status", status);
        response.headers().firstValue("x-litellm-call-id")
                .filter(id -> id.matches("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"))
                .ifPresent(id -> operation.field("litellm_call_id", id));
        response.headers().firstValue("x-litellm-response-cost")
                .ifPresent(cost -> recordCost(operation, cost));
        if (status < 200 || status >= 300) {
            // Usage takes precedence over an HTTP error. Only clear pre-generation
            // rejections can release the hold. A timeout or 5xx is ambiguous.
            JsonNode errorPayload = readErrorPayload(response.body());
            if (errorPayload.hasNonNull("usage")) {
                operation.field("budget_cost_usd", hold.settle(usage(errorPayload, path.equals("/v1/chat/completions")))
                        .toPlainString());
            } else {
                switch (status) {
                    case 400, 401, 403, 404, 413, 422, 429 -> hold.rejected();
                }
            }
            throw gatewayFailure(status, errorPayload.path("error"));
        }
        try {
            JsonNode payload = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(response.body());
            if (payload == null || !payload.isObject()) {
                throw protocolError();
            }
            return payload;
        } catch (JsonProcessingException ignored) {
            throw protocolError();
        }
    }

    private static void recordCost(TaskTelemetry.Operation operation, String cost) {
        try {
            double amount = Double.parseDouble(cost);
            if (Double.isFinite(amount) && amount >= 0) {
                operation.field("cost_usd", amount);
            }
        } catch (NumberFormatException ignored) {
            // Omit unavailable costs rather than treating them as zero.
        }
    }

    private ContractException gatewayFailure(int status, JsonNode error) {
        if ("budget_exceeded".equals(error.path("type").asText())
                || "credit_balance_exhausted".equals(error.at("/provider_specific_fields/code").asText())
                || "insufficient_quota".equals(error.path("code").asText())
                || "insufficient_quota".equals(error.at("/provider_specific_fields/code").asText())) {
            return failure(ErrorCode.BUDGET_EXCEEDED, "Model budget or provider credits exhausted", false);
        }
        if ((status == 400 || status == 413) && "context_length_exceeded".equals(error.path("code").asText())) {
            return failure(ErrorCode.CONTEXT_OVERFLOW, "Model context window exceeded", false);
        }
        if (status == 429) {
            return failure(ErrorCode.RATE_LIMITED, "LiteLLM rate limit exceeded", true);
        }
        if (status == 408 || status == 504) {
            return failure(ErrorCode.TIMEOUT, "Истекло время ожидания модели.", false);
        }
        if (status == 400 || status == 422) {
            return failure(ErrorCode.LLM_REJECTED, "Запрос отклонён провайдером.", false);
        }
        return failure(ErrorCode.LLM_UNAVAILABLE, "LiteLLM returned HTTP " + status, status >= 500);
    }

    private JsonNode readErrorPayload(String body) {
        try {
            JsonNode payload = json.readTree(body);
            if (payload != null) {
                return payload;
            }
        } catch (JsonProcessingException ignored) {
            // Fall back to the HTTP status without exposing the upstream body.
        }
        return MissingNode.getInstance();
    }

    private static Duration remainingTime(ExecutionContext context) {
        Duration remaining = Duration.between(Instant.now(), context.getDeadline());
        if (remaining.isZero() || remaining.isNegative()) {
            throw deadlineExceeded();
        }
        return remaining;
    }

    private static TokenUsage usage(JsonNode response, boolean chat) {
        JsonNode usage = response.path("usage");
        if (usage.isNull() || usage.isMissingNode()) {
            return null;
        }
        JsonNode output = usage.path("completion_tokens");
        JsonNode details = usage.path("prompt_tokens_details");
        try {
            return new TokenUsage(tokenCount(usage.path("prompt_tokens")),
                    !chat && (output.isMissingNode() || output.isNull()) ? 0 : tokenCount(output),
                    optionalCount(details.path("cached_tokens")), optionalCount(details.path("cache_write_tokens")));
        } catch (IllegalArgumentException invalid) {
            throw protocolError();
        }
    }

    private static long optionalCount(JsonNode value) {
        return value.isMissingNode() || value.isNull() ? 0 : tokenCount(value);
    }

    private static long tokenCount(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) {
            throw protocolError();
        }
        return value.longValue();
    }

    private static String requiredText(JsonNode object, String field) {
        JsonNode value = object.path(field);
        if (!value.isTextual() || value.textValue().isBlank()) {
            throw protocolError();
        }
        return value.textValue();
    }

    private static ContractException deadlineExceeded() {
        return failure(ErrorCode.DEADLINE_EXCEEDED, "Task deadline exceeded", false);
    }

    private static ContractException protocolError() {
        return failure(ErrorCode.LLM_PROTOCOL_ERROR, "Invalid LiteLLM response", false);
    }

    private static ContractException failure(ErrorCode code, String message, boolean retryable) {
        return new ContractException(new ErrorInfo(code, message, retryable));
    }
}
