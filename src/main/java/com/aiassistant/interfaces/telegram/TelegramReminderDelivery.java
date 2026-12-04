package com.aiassistant.interfaces.telegram;

import com.aiassistant.config.OwnerIdentity;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.reminder.DeliveryPort;
import com.aiassistant.contracts.reminder.DeliveryRequest;
import com.aiassistant.contracts.task.Channel;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "assistant.telegram.enabled", havingValue = "true")
class TelegramReminderDelivery implements DeliveryPort {
    private final OwnerIdentity identity;
    private final TelegramClient client;

    TelegramReminderDelivery(OwnerIdentity identity, TelegramClient client) {
        this.identity = identity;
        this.client = client;
    }

    @Override
    public void deliver(DeliveryRequest request) {
        if (request.getChannel() != Channel.TELEGRAM || !identity.telegramOwner().equals(request.getOwnerId())) {
            throw failure(ErrorCode.ACCESS_DENIED, "No Telegram delivery route for this owner", false);
        }
        try {
            client.send(identity.telegramDestination(), "Reminder\n" + request.getText());
        } catch (TelegramClient.Failure e) {
            throw failure(e.rateLimited() ? ErrorCode.RATE_LIMITED : ErrorCode.INTEGRATION_UNAVAILABLE,
                "Telegram reminder delivery failed", e.retryable());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw failure(ErrorCode.INTERRUPTED, "Telegram reminder delivery was interrupted", true);
        }
    }

    private static ContractException failure(ErrorCode code, String message, boolean retryable) {
        return new ContractException(new ErrorInfo(code, message, retryable));
    }
}
