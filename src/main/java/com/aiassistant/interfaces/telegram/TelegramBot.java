package com.aiassistant.interfaces.telegram;

import com.aiassistant.budget.BudgetController;
import com.aiassistant.budget.CostReportService;
import com.aiassistant.budget.subscription.SubscriptionMonitor;
import com.aiassistant.config.OwnerIdentity;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.PageRequest;
import com.aiassistant.contracts.memory.Conversation;
import com.aiassistant.contracts.memory.ConversationService;
import com.aiassistant.contracts.memory.MemoryService;
import com.aiassistant.contracts.task.TaskService;
import com.aiassistant.contracts.task.TaskStatus;
import com.aiassistant.contracts.task.TaskView;
import com.aiassistant.gateway.ModelInfoService;
import com.aiassistant.context.ContextReportService;
import com.aiassistant.host.HostRecovery;
import com.aiassistant.interfaces.DialogCommand;
import com.aiassistant.interfaces.MemoryCommand;
import com.aiassistant.project.ProjectCommands;
import com.aiassistant.project.ProjectQuestions;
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
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

@Component
@ConditionalOnProperty(name = "assistant.telegram.enabled", havingValue = "true")
class TelegramBot {
    private static final Logger LOG = LoggerFactory.getLogger(TelegramBot.class);
    private static final String HELP = """
        Отправьте сообщение или выберите команду.
        /model — показать модель, способ подключения и эмбеддинги
        /context [номер] — состав последнего запроса и расход токенов за диалог
        /cost [ГГГГ-ММ-ДД] — токены, расходы и кэш за день по моделям и типам задач
        /budget — расходы, резерв владельца и темп фоновой работы
        /limits — остаток подписки Codex на 5 часов и неделю
        /host — состояние сервисов после сна
        /memory [страница] — факты из общей памяти
        /forget номер — удалить факт с подтверждением
        /new [название] — создать и выбрать диалог
        /conversations — список диалогов
        /use номер — выбрать диалог
        /rename номер название — переименовать диалог
        /delete номер — удалить диалог с подтверждением
        /tasks — последние задачи текущего диалога
        /status — последняя задача и её результат
        /status номер — открыть задачу из /tasks
        Для сообщения с начальным / используйте //.
        """ + "\n" + ProjectCommands.HELP;
    private final TelegramClient client;
    private final OwnerIdentity identity;
    private final ConversationService conversations;
    private final TaskService tasks;
    private final TelegramTasks telegram;
    private final ModelInfoService models;
    private final MemoryService memory;
    private final BudgetController budget;
    private final SubscriptionMonitor subscription;
    private final HostRecovery host;
    private final ContextReportService contextReports;
    private final CostReportService costReports;
    private final ProjectCommands projects;
    private final ProjectQuestions questions;
    private Instant checkQuestions = Instant.MIN;
    private final UUID owner;
    private final long destination;
    private final Thread polling = Thread.ofVirtual().name("telegram-bot").unstarted(this::poll);
    private volatile boolean stopping;
    // One authorized private chat, processed by the polling thread. Keep the menu stable across new requests.
    private UUID menuConversation;
    private List<UUID> menuTasks = List.of();

    TelegramBot(TelegramClient client, OwnerIdentity identity, ConversationService conversations, TaskService tasks,
            TelegramTasks telegram, ModelInfoService models, MemoryService memory, BudgetController budget,
            SubscriptionMonitor subscription, HostRecovery host, ContextReportService contextReports, CostReportService costReports,
            ProjectCommands projects, ProjectQuestions questions) {
        this.questions = questions;
        this.projects = projects;
        this.costReports = costReports;
        this.contextReports = contextReports;
        this.host = host;
        this.subscription = subscription;
        this.budget = budget;
        this.memory = memory;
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
        long backoff = 2;
        while (!stopping) {
            long retry;
            try {
                deliverResults();
                deliverBudgetNotice();
                deliverQuestions(Instant.now());
                if (Duration.between(lastUpdate, Instant.now()).toDays() >= 6) {
                    offset = null;
                }
                for (JsonNode update : client.updates(offset, telegram.waitingForResult(owner, destination))) {
                    var updateId = update.path("update_id");
                    if (!updateId.isIntegralNumber() || !updateId.canConvertToLong() || updateId.longValue() < 0
                            || updateId.longValue() == Long.MAX_VALUE) {
                        throw new TelegramClient.Failure(2);
                    }
                    handleUpdate(updateId.longValue(), update.path("message"));
                    offset = updateId.longValue() + 1;
                    lastUpdate = Instant.now();
                }
                backoff = 2;
                continue;
            } catch (TelegramClient.Failure e) {
                retry = Math.max(e.retrySeconds(), e.retryable() ? backoff : 60);
                if (backoff == 2) LOG.warn("Telegram unavailable, retrying automatically");
                backoff = Math.min(60, backoff * 2);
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
        try {
            String reply;
            try {
                String input = text.textValue();
                if (!input.startsWith("/") || input.startsWith("//")) {
                    UUID task = telegram.enqueue(owner, chatId, update, input.startsWith("//") ? input.substring(1) : input);
                    if (task != null) {
                        long messageId = client.sendWaiting(chatId);
                        if (messageId > 0) telegram.rememberWaitingMessage(task, messageId);
                    }
                    return;
                }
                reply = command(input, update);
            } catch (ContractException e) {
                reply = e.getError().getMessage();
            } catch (IllegalArgumentException e) {
                reply = "Проверьте команду. Список команд доступен через /help.";
            }
            client.send(chatId, reply);
        } catch (TelegramClient.Failure e) {
            LOG.warn("Telegram acknowledgement could not be sent");
        }
    }

    void deliverBudgetNotice() throws InterruptedException {
        var notice = budget.claimBudgetNotice();
        if (notice == null) return;
        try {
            client.send(destination, notice.text());
            budget.budgetNoticeSent(notice);
        } catch (TelegramClient.Failure failure) {
            LOG.warn("Telegram budget notice delivery failed, will retry after lease expiry");
        }
    }

    void deliverQuestions(Instant now) throws InterruptedException {
        if (now.isBefore(checkQuestions)) return;
        checkQuestions = now.plusSeconds(30);
        try {
            var notice = questions.claim(owner, now);
            if (notice == null) return;
            client.send(destination, notice.text());
            questions.sent(notice);
        } catch (TelegramClient.Failure | RuntimeException e) {
            LOG.warn("Project questions pending after {}", e.getClass().getSimpleName());
        }
    }

    void deliverResults() throws TelegramClient.Failure, InterruptedException {
        for (var delivery : telegram.due(owner, destination)) {
            try {
                client.deliver(delivery.chatId(), delivery.waitingMessageId(), format(tasks.get(owner, delivery.taskId())));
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

    private String command(String text, long update) {
        var parts = text.strip().split("\\s+", 2);
        if (ProjectCommands.recognizes(parts[0])) return projects.telegram(owner, text, update);
        String arg = parts.length == 2 ? parts[1] : "";
        return switch (parts[0]) {
            case "/start", "/help" -> HELP;
            case "/model" -> models.current().getText();
            case "/context" -> context(arg);
            case "/cost" -> costReports.report(arg).getText();
            case "/budget" -> budget.status().getText();
            case "/limits" -> subscription.current().getText();
            case "/host" -> host.status().getText();
            case "/memory", "/forget" -> memoryCommand(parts[0], arg);
            case "/new" -> "Выбран диалог " + conversationLine(telegram.create(owner, arg.isBlank() ? "Telegram" : arg));
            case "/use", "/rename", "/delete" -> dialog(parts[0], arg);
            case "/conversations" -> listDialogs(arg);
            case "/tasks" -> taskMenu();
            case "/status" -> status(arg);
            default -> "Неизвестная команда. Введите /help.";
        };
    }

    private String context(String arg) {
        long number;
        try {
            number = DialogCommand.contextNumber(arg, arg.isBlank() ? telegram.selectedNumber(owner) : null);
        } catch (IllegalArgumentException invalid) {
            return invalid.getMessage();
        }
        return contextReports.report(owner, number).getText();
    }

    private String memoryCommand(String command, String arg) {
        try {
            if (command.equals("/memory")) {
                return MemoryCommand.list(memory.facts(owner,
                    new PageRequest(MemoryCommand.offset(arg), MemoryCommand.PAGE_SIZE)));
            }
            var action = MemoryCommand.parseForget(arg);
            if (!action.confirmed()) return MemoryCommand.confirmation(memory.fact(owner, action.number()));
            memory.forget(owner, action.number());
            return MemoryCommand.deleted(action.number());
        } catch (IllegalArgumentException invalid) {
            return invalid.getMessage();
        }
    }

    private String taskMenu() {
        Long number = telegram.selectedNumber(owner);
        if (number == null) return "Выберите диалог через /use или создайте его через /new.";
        var conversation = conversations.byNumber(owner, number);
        var rows = telegram.recent(owner, conversation.getId(), 20);
        menuConversation = conversation.getId();
        menuTasks = rows.stream().map(TelegramTasks.TaskSummary::id).toList();
        if (rows.isEmpty()) return "В этом диалоге пока нет задач.";
        var menu = new StringBuilder("Задачи диалога ").append(conversationLine(conversation));
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            menu.append("\n").append(i + 1).append(". ").append(row.preview()).append(" · ").append(label(row.status()));
        }
        return menu.append("\n\nОткрыть задачу → /status 1").toString();
    }

    private String status(String arg) {
        // Keep links from older messages and the CLI working without displaying technical IDs.
        if (arg.length() == 36) return format(tasks.get(owner, UUID.fromString(arg)));
        Long number = telegram.selectedNumber(owner);
        if (number == null) return "Выберите диалог через /use или создайте его через /new.";
        UUID conversation = conversations.byNumber(owner, number).getId();
        if (arg.isEmpty()) {
            var latest = tasks.list(owner, conversation, new PageRequest(0, 1)).getItems();
            return latest.isEmpty() ? "В этом диалоге пока нет задач." : format(latest.getFirst());
        }
        if (conversation.equals(menuConversation)) {
            try {
                int index = Integer.parseInt(arg);
                if (index > 0 && index <= menuTasks.size()) return format(tasks.get(owner, menuTasks.get(index - 1)));
            } catch (NumberFormatException ignored) {
                // Show the same hint for invalid and out-of-range numbers.
            }
        }
        return "Выберите номер из списка /tasks. Например, /status 1.";
    }

    private String listDialogs(String arg) {
        int offset = arg.isEmpty() ? 0 : Integer.parseInt(arg);
        var page = conversations.list(owner, new PageRequest(offset, 20));
        if (page.getItems().isEmpty()) return "Список пуст. Создайте диалог через /new.";
        Long selected = telegram.selectedNumber(owner);
        String lines = page.getItems().stream()
            .map(c -> conversationLine(c) + (selected != null && selected == c.getNumber() ? "  ← текущий" : ""))
            .collect(Collectors.joining("\n"));
        return lines + (page.isHasMore() ? "\nДальше → /conversations " + (offset + page.getItems().size()) : "");
    }

    private String dialog(String command, String arg) {
        DialogCommand action;
        try {
            action = DialogCommand.parse(command, arg);
        } catch (IllegalArgumentException invalid) {
            return invalid.getMessage();
        }
        long number = action.number();
        return switch (command) {
            case "/use" -> "Выбран диалог " + conversationLine(telegram.select(owner, number));
            case "/rename" -> "Диалог №" + number + " переименован в «"
                + conversations.rename(owner, number, action.title()).getTitle() + "».";
            case "/delete" -> {
                if (!action.confirmed()) yield action.confirmation(conversations.byNumber(owner, number).getTitle());
                conversations.delete(owner, number);
                yield "Диалог №" + number + " удалён.";
            }
            default -> HELP;
        };
    }

    private static String conversationLine(Conversation conversation) {
        return "№" + conversation.getNumber() + " «" + conversation.getTitle() + "»";
    }

    private static String label(TaskStatus status) {
        return switch (status) {
            case QUEUED -> "Ожидает";
            case RUNNING -> "В работе";
            case SUCCEEDED -> "Готово";
            case FAILED -> "Ошибка";
        };
    }

    private static String format(TaskView task) {
        if (task.getStatus() == TaskStatus.SUCCEEDED) {
            return task.getAnswer().isBlank() ? "Задача выполнена." : task.getAnswer();
        }
        if (task.getStatus() == TaskStatus.FAILED) {
            return switch (task.getError().getCode()) {
                case INTERRUPTED -> "Выполнение прервано. Проверьте результат перед повтором.";
                case RATE_LIMITED -> "Слишком много запросов. Попробуйте позже.";
                case BUDGET_EXCEEDED -> "Недостаточно бюджета для вызова или исчерпан лимит модели. Проверьте /budget.";
                case LLM_UNAVAILABLE, LLM_PROTOCOL_ERROR -> "Не удалось получить ответ от модели. Попробуйте позже.";
                case TIMEOUT, DEADLINE_EXCEEDED -> "Время ожидания истекло. Проверьте результат перед повтором.";
                case CONTEXT_OVERFLOW -> "Диалог слишком длинный. Начните новый через /new.";
                default -> "Не удалось выполнить задачу. " + task.getError().getMessage();
            };
        }
        return "Жду ответ…";
    }
}
