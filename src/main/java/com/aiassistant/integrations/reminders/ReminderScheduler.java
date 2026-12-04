package com.aiassistant.integrations.reminders;

import com.aiassistant.config.OwnerIdentity;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.reminder.DeliveryPort;
import com.aiassistant.contracts.reminder.DeliveryRequest;
import com.aiassistant.contracts.task.Channel;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
@ConditionalOnProperty(name = "assistant.telegram.enabled", havingValue = "true")
class ReminderScheduler {
    private static final Logger LOG = LoggerFactory.getLogger(ReminderScheduler.class);
    private final JdbcReminderService reminders;
    private final DeliveryPort delivery;
    private final UUID owner;
    private final Thread worker = Thread.ofVirtual().name("reminder-scheduler").unstarted(this::run);
    private volatile boolean stopping;

    @Autowired
    ReminderScheduler(JdbcReminderService reminders, DeliveryPort delivery, OwnerIdentity identity) {
        this(reminders, delivery, identity.telegramOwner());
    }

    ReminderScheduler(JdbcReminderService reminders, DeliveryPort delivery, UUID owner) {
        this.reminders = reminders;
        this.delivery = delivery;
        this.owner = owner;
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        worker.start();
    }

    @PreDestroy
    void stop() throws InterruptedException {
        stopping = true;
        worker.interrupt();
        worker.join();
    }

    private void run() {
        while (!stopping) {
            try {
                if (deliverNext()) {
                    continue;
                }
            } catch (RuntimeException e) {
                LOG.warn("Reminder scheduler paused after {}", e.getClass().getSimpleName());
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    boolean deliverNext() {
        var claim = reminders.claim(owner);
        if (claim.isEmpty()) {
            return false;
        }
        var attempt = claim.get();
        ErrorInfo error = null;
        try {
            delivery.deliver(new DeliveryRequest(owner, Channel.TELEGRAM, attempt.deliveryId(), attempt.reminder().getText()));
        } catch (ContractException exception) {
            error = exception.getError();
        } catch (RuntimeException exception) {
            error = new ErrorInfo(ErrorCode.INTERNAL_ERROR, "Reminder delivery failed", false);
        }
        boolean interrupted = Thread.interrupted();
        try {
            if (error == null) {
                reminders.sent(attempt);
            } else if (reminders.failed(attempt, error)) {
                LOG.warn("Reminder delivery {} stopped with {}", attempt.deliveryId(), error.getCode());
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        return true;
    }
}
