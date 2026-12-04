package com.aiassistant.integrations.calendar;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

record CalendarPage(List<Event> events, boolean truncated) {
    static final int LIMIT = 100;

    static CalendarPage of(List<Event> events, boolean more) {
        return new CalendarPage(List.copyOf(events.subList(0, Math.min(events.size(), LIMIT))),
            more || events.size() > LIMIT);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Event(String title, String start, String end, boolean allDay, String source, String url) {}
}
