package com.aiassistant.budget;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

public record SubscriptionPace(State state, int reservePercent, Integer fiveHourFree, Integer weeklyFree,
        Instant observedAt, long intervalSeconds, String limitingWindow, Instant retryAt) {

    public enum State { READY, DISABLED, NO_DATA, RESERVE, IN_FLIGHT, NEED_SAMPLE, WAIT }

    boolean ready() {
        return state == State.READY;
    }

    String describe() {
        if (state == State.DISABLED) return "Подписка · мониторинг выключен";
        if (state == State.NO_DATA) return "Подписка · нет свежего замера";
        String title = "Подписка · резерв " + reservePercent + "% каждого окна";
        String available = "\nФону сверх резерва · 5 ч " + fiveHourFree + " п.п. · неделя " + weeklyFree + " п.п.";
        if (intervalSeconds == 0) return title + available;
        Duration step = Duration.ofSeconds(intervalSeconds);
        String interval = (step.toHours() > 0 ? step.toHours() + " ч " : "")
                + (step.toMinutesPart() > 0 ? step.toMinutesPart() + " мин " : "")
                + (step.toSecondsPart() > 0 ? step.toSecondsPart() + " с" : "");
        return title + available + "\nИнтервал по подписке " + interval.strip() + " · " + limitingWindow;
    }

    String explanation(ZoneId zone) {
        String reason = switch (state) {
            case READY -> "можно запустить один вызов";
            case DISABLED -> "нужен мониторинг /limits";
            case NO_DATA -> "ждём актуальные данные обоих окон";
            case RESERVE -> "остался резерв владельца · " + limitingWindow;
            case IN_FLIGHT -> "вызов подписки уже выполняется";
            case NEED_SAMPLE -> "ждём замер после последнего вызова";
            case WAIT -> "пауза по подписке · " + limitingWindow;
        };
        return retryAt == null ? reason : reason + ", перепроверка "
                + DateTimeFormatter.ofPattern("dd.MM HH:mm:ss").withZone(zone).format(retryAt);
    }
}
