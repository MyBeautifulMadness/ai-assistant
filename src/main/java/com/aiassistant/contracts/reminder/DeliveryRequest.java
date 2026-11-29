package com.aiassistant.contracts.reminder;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Objects;
import java.util.UUID;
import com.aiassistant.contracts.task.Channel;

public final class DeliveryRequest {
    private final UUID ownerId;
    private final Channel channel;
    private final UUID deliveryId;
    private final String text;

    @JsonCreator
    public DeliveryRequest(@JsonProperty("ownerId") UUID ownerId,
            @JsonProperty("channel") Channel channel,
            @JsonProperty("deliveryId") UUID deliveryId,
            @JsonProperty("text") String text) {
        this.ownerId = Objects.requireNonNull(ownerId, "ownerId");
        this.channel = Objects.requireNonNull(channel, "channel");
        this.deliveryId = Objects.requireNonNull(deliveryId, "deliveryId");
        this.text = Objects.requireNonNull(text, "text");
    }

    public UUID getOwnerId() {
        return ownerId;
    }

    public Channel getChannel() {
        return channel;
    }

    public UUID getDeliveryId() {
        return deliveryId;
    }

    public String getText() {
        return text;
    }
}
