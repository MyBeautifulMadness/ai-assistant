package com.aiassistant.interfaces.telegram;

import com.aiassistant.config.OwnerIdentity;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.PageRequest;
import com.aiassistant.contracts.memory.Conversation;
import com.aiassistant.contracts.memory.ConversationService;
import com.aiassistant.contracts.task.TaskService;
import com.aiassistant.contracts.task.TaskStatus;
import com.aiassistant.contracts.task.TaskView;
import com.aiassistant.gateway.ModelInfoService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.stream.Collectors;

@Component
@ConditionalOnProperty(name = "assistant.telegram.enabled", havingValue = "true")
class TelegramBot {
    private static final Logger LOG = LoggerFactory.getLogger(TelegramBot.class);
    private static final PageRequest FIRST_PAGE = new PageRequest(0, 20);
    private static final String HELP = """
        Send a message to queue a task.
        /model — показать модель, способ подключения и эмбеддинги
        /new [title] — create and select a conversation
        /conversations — list conversations
        /use <conversation-id> — select a conversation
        /tasks — list tasks in the selected conversation
        /status <task-id> — show status and result
        """;
    private final TelegramClient client;
    private final OwnerIdentity identity;
    private final ConversationService conversations;
    private final TaskService tasks;
    private final TelegramTasks telegram;
    private final ModelInfoService models;
    private final UUID owner;
    private final long destination;
    private final Thread polling = Thread.ofVirtual().name("telegram-bot").unstarted(this::poll);
    private volatile boolean stopping;

    TelegramBot(TelegramClient client, OwnerIdentity identity, ConversationService conversations, TaskService tasks,
            TelegramTasks telegram, ModelInfoService models) {
        this.client = client;
        this.identity = identity;
        this.conversations = conversations;
        this.tasks = tasks;
        this.telegram = telegram;
        this.models = models;
        owner = identity.telegramOwner();
        destination = identity.telegramDestination();
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        polling.start();
    }

    @PreDestroy
    void stop() throws InterruptedException {
        stopping = true;
        polling.interrupt();
        polling.join();
    }

    private void poll() {
        Long offset = null;
        Instant lastUpdate = Instant.now();
        while (!stopping) {
            long retry;
            try {
                deliverResults();
                if (Duration.between(lastUpdate, Instant.now()).toDays() >= 6) {
                    offset = null;
                }
                for (JsonNode update : client.updates(offset)) {
                    var updateId = update.path("update_id");
                    if (!updateId.isIntegralNumber() || !updateId.canConvertToLong() || updateId.longValue() < 0
                            || updateId.longValue() == Long.MAX_VALUE) {
                        throw new TelegramClient.Failure(2);
                    }
                    handleUpdate(updateId.longValue(), update.path("message"));
                    offset = updateId.longValue() + 1;
                    lastUpdate = Instant.now();
                }
                continue;
            } catch (TelegramClient.Failure e) {
                LOG.warn("Telegram request failed; retrying after {} seconds", e.retrySeconds());
                retry = e.retryable() ? e.retrySeconds() : 60;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                LOG.warn("Telegram polling paused after {}", e.getClass().getSimpleName());
                retry = 2;
            }
            try {
                Thread.sleep(Duration.ofSeconds(retry));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    void handleUpdate(long update, JsonNode message) throws InterruptedException {
        long user = message.path("from").path("id").asLong();
        JsonNode chat = message.path("chat");
        long chatId = chat.path("id").asLong();
        JsonNode text = message.path("text");
        if (identity.authenticateTelegram(user, chatId, chat.path("type").asText()).isEmpty()
                || !text.isTextual() || text.textValue().isBlank()) {
            return;
        }
        String reply;
        try {
            reply = reply(update, chatId, text.textValue());
        } catch (ContractException e) {
            reply = e.getError().getCode() + ": " + e.getError().getMessage();
        } catch (IllegalArgumentException e) {
            reply = "Invalid command or request. Use /help.";
        }
        try {
            client.send(chatId, reply);
        } catch (TelegramClient.Failure e) {
            LOG.warn("Telegram acknowledgement could not be sent");
        }
    }

    void deliverResults() throws TelegramClient.Failure, InterruptedException {
        for (var delivery : telegram.due(owner, destination)) {
            try {
                client.send(delivery.chatId(), format(tasks.get(owner, delivery.taskId())));
                telegram.sent(delivery);
            } catch (TelegramClient.Failure e) {
                if (!e.retryable()) {
                    telegram.abandon(delivery);
                    LOG.warn("Telegram rejected task result delivery for {}", delivery.taskId());
                    continue;
                }
                telegram.retry(delivery, Math.max(e.retrySeconds(), 5L << delivery.attempts()));
                if (delivery.attempts() == 7) {
                    LOG.warn("Telegram delivery exhausted retries for task {}", delivery.taskId());
                }
                if (e.retrySeconds() > 2) {
                    throw e;
                }
            }
        }
    }

    private String reply(long update, long chat, String text) {
        if (!text.startsWith("/")) {
            var task = telegram.enqueue(owner, chat, update, text);
            return "Task " + task.getId() + " • " + task.getStatus() + "\nConversation " + task.getConversationId();
        }
        var parts = text.strip().split("\\s+", 2);
        String arg = parts.length == 2 ? parts[1] : "";
        return switch (parts[0]) {
            case "/start", "/help" -> HELP;
            case "/model" -> models.current().getText();
            case "/new" -> "Selected " + conversationLine(telegram.create(owner, arg.isBlank() ? "Telegram" : arg));
            case "/use" -> "Selected " + conversationLine(telegram.select(owner, UUID.fromString(arg)));
            case "/conversations" -> conversations.list(owner, FIRST_PAGE).getItems().stream()
                .map(TelegramBot::conversationLine).collect(Collectors.joining("\n", "Conversations\n", ""));
            case "/tasks" -> {
                UUID conversation = telegram.current(owner).getId();
                yield tasks.list(owner, conversation, FIRST_PAGE).getItems().stream()
                    .map(task -> task.getId() + " • " + task.getStatus())
                    .collect(Collectors.joining("\n", "Tasks in " + conversation + "\n", ""));
            }
            case "/status" -> format(tasks.get(owner, UUID.fromString(arg)));
            default -> HELP;
        };
    }

    private static String conversationLine(Conversation conversation) {
        return conversation.getId() + " • " + conversation.getTitle();
    }

    private static String format(TaskView task) {
        String header = "Task " + task.getId() + " • " + task.getStatus();
        if (task.getStatus() == TaskStatus.SUCCEEDED) {
            return header + "\n" + task.getAnswer();
        }
        if (task.getStatus() == TaskStatus.FAILED) {
            return header + "\n" + task.getError().getCode() + ": " + task.getError().getMessage();
        }
        return header;
    }
}
