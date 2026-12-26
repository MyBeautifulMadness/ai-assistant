package com.aiassistant.budget;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.llm.TokenUsage;

import java.math.BigDecimal;

/** Standard text prices in USD per million tokens. See SYSTEM_TOOLS_AND_INTERFACES.md for sources. */
enum ModelTariff {
    ASTRA("chatgpt_plan/gpt-6.3-astra", true, new Prices("8", "0.40", "10", "40")),
    SOL("chatgpt_plan/gpt-6.2-sol", true, new Prices("2", "0.10", "2.50", "10")),
    MINI("openai/gpt-4o-mini", true, new Prices("0.15", "0.075", "0.15", "0.60")),
    EMBEDDING("openai/text-embedding-3-small", false, new Prices("0.02", "0.02", "0.02", "0")),
    LOCAL_CHAT("openai/qwen3:4b-instruct-2507-q4_K_M", true, Prices.FREE),
    LOCAL_EMBEDDING("hosted_vllm/assistant-embedding-qwen3:4b-local", false, Prices.FREE);

    private static final Prices LONG_CONTEXT = new Prices("16", "0.80", "20", "60");
    private static final Prices SOL_LONG_CONTEXT = new Prices("4", "0.20", "5", "15");
    private final String route;
    private final boolean chat;
    private final Prices standard;

    String route() {
        return route;
    }

    static String displayName(String route) {
        for (var tariff : values()) {
            if (tariff.route.equals(route)) return switch (tariff) {
                case ASTRA -> "GPT-6.3 Astra";
                case SOL -> "GPT-6.2 Sol";
                case MINI -> "GPT-4o mini";
                case EMBEDDING -> "text-embedding-3-small";
                case LOCAL_CHAT -> "Qwen3 4B Instruct";
                case LOCAL_EMBEDDING -> "Qwen3 Embedding 4B";
            };
        }
        return route;
    }

    String operation() {
        return chat ? "CHAT" : "EMBED";
    }

    ModelTariff(String route, boolean chat, Prices standard) {
        this.route = route;
        this.chat = chat;
        this.standard = standard;
    }

    static ModelTariff resolve(String deployment, boolean chat) {
        for (var tariff : values()) {
            if (tariff.route.equals(deployment) && tariff.chat == chat) return tariff;
        }
        throw new ContractException(new ErrorInfo(ErrorCode.LLM_UNAVAILABLE,
                "Не удалось определить тариф модели через LiteLLM. Вызов отменён.", false));
    }

    BigDecimal maximum(int outputLimit, int inputs) {
        // The plan bridge only checks the answer length AFTER generation. The local context
        // estimate and max_completion_tokens are not enforceable caps for this route.
        return switch (this) {
            case ASTRA -> LONG_CONTEXT.maximum(922_000, 128_000);
            case SOL -> SOL_LONG_CONTEXT.maximum(922_000, 128_000);
            case MINI -> standard.maximum(128_000, Math.min(16_384, outputLimit));
            case EMBEDDING -> standard.maximum(Math.min(300_000L, inputs * 8192L), 0);
            case LOCAL_CHAT, LOCAL_EMBEDDING -> BigDecimal.ZERO;
        };
    }

    boolean subscription() {
        return this == ASTRA || this == SOL;
    }

    // Only the dual-model bridge enforces the small text-only envelope before forwarding.
    // Reserve the entire standard input tier at the cache-write price and ALL possible output.
    BigDecimal shortRequestReserve() {
        if (!subscription()) throw new IllegalStateException("Plan tariff required");
        return standard.maximum(272_000, 128_000);
    }

    BigDecimal cost(TokenUsage usage) {
        Prices prices = standard;
        if (usage.getInputTokens() > 272_000) {
            if (this == ASTRA) prices = LONG_CONTEXT;
            if (this == SOL) prices = SOL_LONG_CONTEXT;
        }
        long regular = usage.getInputTokens() - usage.getCachedTokens() - usage.getCacheWriteTokens();
        return prices.input.multiply(BigDecimal.valueOf(regular))
                .add(prices.read.multiply(BigDecimal.valueOf(usage.getCachedTokens())))
                .add(prices.write.multiply(BigDecimal.valueOf(usage.getCacheWriteTokens())))
                .add(prices.output.multiply(BigDecimal.valueOf(usage.getOutputTokens())))
                .movePointLeft(6);
    }

    private record Prices(BigDecimal input, BigDecimal read, BigDecimal write, BigDecimal output) {
        static final Prices FREE = new Prices("0", "0", "0", "0");

        Prices(String input, String read, String write, String output) {
            this(new BigDecimal(input), new BigDecimal(read), new BigDecimal(write), new BigDecimal(output));
        }

        BigDecimal maximum(long inputTokens, int outputTokens) {
            return input.max(read).max(write).multiply(BigDecimal.valueOf(inputTokens))
                    .add(output.multiply(BigDecimal.valueOf(outputTokens))).movePointLeft(6);
        }
    }
}
