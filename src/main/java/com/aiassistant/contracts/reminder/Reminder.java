package com.aiassistant.contracts.reminder;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Objects;
import java.util.UUID;

public final class Reminder {
    private final UUID id;
    private final UUID ownerId;
    private final String text;
    private final Instant nextAt;
    private final ZoneId zoneId;
    private final Recurrence recurrence;
    private final ReminderStatus status;

    @JsonCreator
    public Reminder(@JsonProperty("id") UUID id,
            @JsonProperty("ownerId") UUID ownerId,
            @JsonProperty("text") String text,
            @JsonProperty("nextAt") Instant nextAt,
            @JsonProperty("zoneId") ZoneId zoneId,
            @JsonProperty("recurrence") Recurrence recurrence,
            @JsonProperty("status") ReminderStatus status) {
        this.id = Objects.requireNonNull(id, "id");
        this.ownerId = Objects.requireNonNull(ownerId, "ownerId");
        this.text = Objects.requireNonNull(text, "text");
        this.nextAt = nextAt;
        this.zoneId = Objects.requireNonNull(zoneId, "zoneId");
        this.recurrence = Objects.requireNonNull(recurrence, "recurrence");
        this.status = Objects.requireNonNull(status, "status");
    }

    public UUID getId() {
        return id;
    }

    public UUID getOwnerId() {
        return ownerId;
    }

    public String getText() {
        return text;
    }

    public Instant getNextAt() {
        return nextAt;
    }

    public ZoneId getZoneId() {
        return zoneId;
    }

    public Recurrence getRecurrence() {
        return recurrence;
    }

    public ReminderStatus getStatus() {
        return status;
    }
}
