package com.aiassistant.gateway;

import com.aiassistant.budget.PlanRouting;
import com.aiassistant.contracts.llm.ModelIdentity;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;

@Service
public final class ModelInfoService implements ModelIdentity {
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private static final String UNKNOWN = "нет данных";
    private final LiteLlmClient gateway;
    private final String chat;
    private final String embedding;
    private final String planLabel;

    public ModelInfoService(LiteLlmClient gateway, @Value("${assistant.llm.chat-model}") String chat,
            @Value("${assistant.llm.embedding-model}") String embedding,
            @Value("${assistant.llm.chatgpt-plan-label:}") String planLabel) {
        this.gateway = gateway;
        this.chat = chat;
        this.embedding = embedding;
        this.planLabel = switch (planLabel) {
            case "Plus", "Pro", "Business", "Go" -> " " + planLabel + " (по настройке)";
            default -> "";
        };
    }

    public record Info(String model, String provider, String authentication, String embedding) {
        public String getText() {
            return "Модель: " + model + "\nПровайдер: " + provider
                + "\nАвторизация: " + authentication + "\nЭмбеддинги: " + embedding;
        }
    }

    public Info current() {
        return resolve(gateway.deployments(TIMEOUT));
    }

    public boolean available() {
        return !route(gateway.deployments(TIMEOUT), chat).isEmpty();
    }

    public boolean usesSubscription() {
        return route(gateway.deployments(TIMEOUT), chat).startsWith("chatgpt_plan/");
    }

    @Override
    public String instruction(Instant deadline) {
        return snapshot(deadline).instruction();
    }

    @Override
    public Snapshot snapshot(Instant deadline) {
        Duration remaining = Duration.between(Instant.now(), deadline);
        var routes = gateway.deployments(remaining.compareTo(TIMEOUT) < 0 ? remaining : TIMEOUT);
        String primary = route(routes, chat);
        String instruction = " You are AI Assistant. When asked about yourself, use the current gateway configuration below "
            + "and the tools provided for this request. Do not guess missing details.\n" + resolve(routes).getText();
        return new Snapshot(instruction, primary, PlanRouting.supported(primary, route(routes, PlanRouting.SOL_ALIAS)));
    }

    private Info resolve(JsonNode routes) {
        String model = route(routes, chat);
        String vectors = switch (route(routes, embedding)) {
            case "hosted_vllm/assistant-embedding-qwen3:4b-local" -> "Qwen3 Embedding 4B (локально)";
            case "openai/text-embedding-3-small" -> "text-embedding-3-small";
            default -> UNKNOWN;
        };
        if (model.startsWith("chatgpt_plan/gpt-")) {
            String id = model.substring("chatgpt_plan/".length());
            String name = id.equals("gpt-6.3-astra") ? "GPT-6.3 Astra" : id;
            if (PlanRouting.supported(model, route(routes, PlanRouting.SOL_ALIAS))) {
                name = "GPT-6.3 Astra и GPT-6.2 Sol (автовыбор по задаче)";
            }
            return new Info(name, "OpenAI", "Подписка ChatGPT" + planLabel, vectors);
        }
        if (model.equals("openai/qwen3:4b-instruct-2507-q4_K_M")) {
            return new Info("Qwen3 4B Instruct 2507 (Q4_K_M)", "Ollama", "Локальный запуск", vectors);
        }
        if (model.startsWith("openai/gpt-")) {
            return new Info(model.substring("openai/".length()), "OpenAI", "API-ключ", vectors);
        }
        return new Info("не определена через LiteLLM", UNKNOWN, UNKNOWN, vectors);
    }

    static String route(JsonNode routes, String alias) {
        // A pool with different targets cannot identify the model of the next request.
        String result = "";
        for (var entry : routes) {
            if (!alias.equals(entry.path("model_name").asText())) continue;
            String value = entry.at("/litellm_params/model").asText("");
            if (!value.matches("[a-z_]+/[A-Za-z0-9._:-]{1,100}") || (!result.isEmpty() && !value.equals(result))) {
                return "";
            }
            result = value;
        }
        return result;
    }
}
