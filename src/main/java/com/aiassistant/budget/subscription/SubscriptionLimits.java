package com.aiassistant.budget.subscription;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

public record SubscriptionLimits(State state, String zone, Sample sample, Instant lastWithoutIdea) {
    public enum State { DISABLED, LOADING, CURRENT, STALE, UNAVAILABLE }

    public record Window(int usedPercent, Instant resetsAt) {
        public Window {
            if (usedPercent < 0 || usedPercent > 100) throw new IllegalArgumentException("Invalid quota");
        }

        public int getRemainingPercent() {
            return 100 - usedPercent;
        }

        boolean expired(Instant now) {
            return resetsAt != null && !now.isBefore(resetsAt);
        }
    }

    public record Sample(Instant observedAt, String plan, Window fiveHour, Window weekly, Boolean ideaRunning) {
        boolean expired(Instant now) {
            return (fiveHour != null && fiveHour.expired(now)) || (weekly != null && weekly.expired(now));
        }
    }

    public String getText() {
        if (state == State.DISABLED) return "Мониторинг Codex выключен. Настройте SUBSCRIPTION_CODEX_EXECUTABLE.";
        if (state == State.LOADING) return "Получаю лимиты Codex. Повторите /limits через несколько секунд.";
        if (state == State.UNAVAILABLE) return "Лимиты Codex недоступны. Проверьте путь к Codex и вход через ChatGPT.";
        return "Лимиты Codex" + ("plus".equals(sample.plan()) ? " · Plus" : "")
                + (state == State.STALE ? "\nДанные устарели. Текущий остаток неизвестен." : "")
                + "\n" + describe("5 часов", sample.fiveHour())
                + "\n" + describe("Неделя", sample.weekly())
                + "\nЗамер " + time(sample.observedAt()) + " · " + zone
                + (lastWithoutIdea == null ? "" : "\nПоследний замер без IDEA " + time(lastWithoutIdea))
                + "\nУ приложения AI Assistant может быть свой лимит в ChatGPT → Usage.";
    }

    private String describe(String label, Window value) {
        if (value == null) return label + " · нет данных";
        return label + " · остаток " + value.getRemainingPercent() + "%"
                + (value.resetsAt() == null ? " · время сброса неизвестно" : " · сброс " + time(value.resetsAt()));
    }

    private String time(Instant instant) {
        return DateTimeFormatter.ofPattern("dd.MM HH:mm:ss").withZone(ZoneId.of(zone)).format(instant);
    }
}
