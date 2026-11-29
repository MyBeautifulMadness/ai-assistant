package com.aiassistant.contracts.reminder;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Objects;

public final class ReminderRequest {
    private final String text;
    private final Instant firstAt;
    private final ZoneId zoneId;
    private final Recurrence recurrence;

    @JsonCreator
    public ReminderRequest(@JsonProperty("text") String text,
            @JsonProperty("firstAt") Instant firstAt,
            @JsonProperty("zoneId") ZoneId zoneId,
            @JsonProperty("recurrence") Recurrence recurrence) {
        this.text = Objects.requireNonNull(text, "text");
        this.firstAt = Objects.requireNonNull(firstAt, "firstAt");
        this.zoneId = Objects.requireNonNull(zoneId, "zoneId");
        this.recurrence = Objects.requireNonNull(recurrence, "recurrence");
    }

    public String getText() {
        return text;
    }

    public Instant getFirstAt() {
        return firstAt;
    }

    public ZoneId getZoneId() {
        return zoneId;
    }

    public Recurrence getRecurrence() {
        return recurrence;
    }
}
