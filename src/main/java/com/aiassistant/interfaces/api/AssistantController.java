package com.aiassistant.interfaces.api;

import com.aiassistant.budget.BudgetController;
import com.aiassistant.budget.BudgetStatus;
import com.aiassistant.budget.CostReport;
import com.aiassistant.budget.CostReportService;
import com.aiassistant.budget.subscription.SubscriptionLimits;
import com.aiassistant.budget.subscription.SubscriptionMonitor;
import com.aiassistant.contracts.common.Page;
import com.aiassistant.contracts.common.PageRequest;
import com.aiassistant.contracts.memory.Conversation;
import com.aiassistant.contracts.memory.ConversationService;
import com.aiassistant.contracts.memory.MemoryService;
import com.aiassistant.memory.ProjectProgress;
import com.aiassistant.contracts.reminder.Reminder;
import com.aiassistant.contracts.reminder.ReminderService;
import com.aiassistant.contracts.task.Channel;
import com.aiassistant.contracts.task.SubmitTaskRequest;
import com.aiassistant.contracts.task.TaskService;
import com.aiassistant.interfaces.api.dto.TaskResponse;
import com.aiassistant.gateway.ModelInfoService;
import com.aiassistant.context.ContextReport;
import com.aiassistant.context.ContextReportService;
import com.aiassistant.host.HostRecovery;
import com.aiassistant.interfaces.api.dto.ConversationView;
import com.aiassistant.interfaces.api.dto.CreateConversationBody;
import com.aiassistant.interfaces.api.dto.MessageView;
import com.aiassistant.interfaces.api.dto.SubmitTaskBody;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

@RestController
@RequestMapping("/api/v1")
class AssistantController {
    private final ConversationService conversations;
    private final TaskService tasks;
    private final ReminderService reminders;
    private final ModelInfoService models;
    private final MemoryService memory;
    private final ProjectProgress progress;
    private final BudgetController budget;
    private final SubscriptionMonitor subscription;
    private final HostRecovery host;
    private final ContextReportService contextReports;
    private final CostReportService costReports;

    AssistantController(ConversationService conversations, TaskService tasks, ReminderService reminders,
            ModelInfoService models, MemoryService memory, BudgetController budget, SubscriptionMonitor subscription,
            HostRecovery host, ContextReportService contextReports, CostReportService costReports,
            ProjectProgress progress) {
        this.progress = progress;
        this.costReports = costReports;
        this.contextReports = contextReports;
        this.host = host;
        this.subscription = subscription;
        this.budget = budget;
        this.memory = memory;
        this.conversations = conversations;
        this.tasks = tasks;
        this.reminders = reminders;
        this.models = models;
    }

    @GetMapping("/model")
    ModelInfoService.Info model() {
        return models.current();
    }

    @GetMapping("/conversations/{number}/context")
    ContextReport context(@AuthenticationPrincipal UUID owner, @PathVariable long number) {
        return contextReports.report(owner, number);
    }

    @GetMapping("/cost")
    CostReport cost(@RequestParam(defaultValue = "") String date) {
        return costReports.report(date);
    }

    @GetMapping("/budget")
    BudgetStatus budget() {
        return budget.status();
    }

    @GetMapping("/limits")
    SubscriptionLimits limits() {
        return subscription.current();
    }

    @GetMapping("/host")
    HostRecovery.Report host() {
        return host.status();
    }

    @GetMapping("/conversations/{number}/progress")
    Map<String, String> progress(@AuthenticationPrincipal UUID owner, @PathVariable long number,
            @RequestParam(defaultValue = "1") int page) {
        return Map.of("text", progress.report(owner, number, page));
    }

    record ProgressBody(String text) {}

    @PostMapping("/conversations/{number}/progress")
    Map<String, String> addProgress(@AuthenticationPrincipal UUID owner, @PathVariable long number,
            @RequestHeader("Idempotency-Key") UUID key, @RequestBody ProgressBody body) {
        return Map.of("text", progress.add(owner, number, body.text(), "cli:" + key));
    }

    @GetMapping("/memory")
    Page<MemoryService.Fact> memory(@AuthenticationPrincipal UUID owner,
            @RequestParam(defaultValue = "0") int offset, @RequestParam(defaultValue = "10") int limit) {
        return memory.facts(owner, new PageRequest(offset, limit));
    }

    @GetMapping("/memory/{number}")
    MemoryService.Fact fact(@AuthenticationPrincipal UUID owner, @PathVariable long number) {
        return memory.fact(owner, number);
    }

    @PostMapping("/memory/{number}/forget")
    Map<String, Long> forget(@AuthenticationPrincipal UUID owner, @PathVariable long number,
            @RequestParam boolean confirm) {
        if (!confirm) throw new IllegalArgumentException("Confirmation required");
        memory.forget(owner, number);
        return Map.of("number", number);
    }

    @PostMapping("/conversations")
    @ResponseStatus(HttpStatus.CREATED)
    ConversationView create(@AuthenticationPrincipal UUID owner, @RequestBody CreateConversationBody body) {
        return view(conversations.create(owner, body.getTitle()));
    }

    @GetMapping("/conversations")
    Page<ConversationView> conversations(@AuthenticationPrincipal UUID owner,
            @RequestParam(defaultValue = "0") int offset, @RequestParam(defaultValue = "20") int limit) {
        return map(conversations.list(owner, new PageRequest(offset, limit)), AssistantController::view);
    }

    @GetMapping("/conversations/{number}")
    ConversationView conversation(@AuthenticationPrincipal UUID owner, @PathVariable long number) {
        return view(conversations.byNumber(owner, number));
    }

    @PostMapping("/conversations/{number}/rename")
    ConversationView rename(@AuthenticationPrincipal UUID owner, @PathVariable long number,
            @RequestBody CreateConversationBody body) {
        return view(conversations.rename(owner, number, body.getTitle()));
    }

    @PostMapping("/conversations/{number}/delete")
    ConversationView delete(@AuthenticationPrincipal UUID owner, @PathVariable long number,
            @RequestParam boolean confirm) {
        if (!confirm) throw new IllegalArgumentException("Confirmation required");
        var dialog = conversations.byNumber(owner, number);
        conversations.delete(owner, number);
        return view(dialog);
    }

    @GetMapping("/conversations/{number}/messages")
    Page<MessageView> messages(@AuthenticationPrincipal UUID owner, @PathVariable long number,
            @RequestParam(defaultValue = "0") int offset, @RequestParam(defaultValue = "20") int limit) {
        return map(conversations.history(owner, conversations.byNumber(owner, number).getId(), new PageRequest(offset, limit)), message ->
            new MessageView(message.getId(), message.getTaskId(), message.getSequence(),
                message.getMessage().getRole(), message.getMessage().getContent(), message.getCreatedAt()));
    }

    @PostMapping("/conversations/{number}/tasks")
    @ResponseStatus(HttpStatus.ACCEPTED)
    TaskResponse submit(@AuthenticationPrincipal UUID owner, @PathVariable long number,
            @RequestHeader("Idempotency-Key") UUID key, @RequestBody SubmitTaskBody body) {
        var id = conversations.byNumber(owner, number).getId();
        return TaskResponse.of(tasks.submit(owner, new SubmitTaskRequest(id, body.getText(), Channel.CLI, key.toString())), number);
    }

    @GetMapping("/tasks/{id}")
    TaskResponse task(@AuthenticationPrincipal UUID owner, @PathVariable UUID id) {
        var task = tasks.get(owner, id);
        return TaskResponse.of(task, conversations.get(owner, task.getConversationId()).getNumber());
    }

    @GetMapping("/conversations/{number}/tasks")
    Page<TaskResponse> tasks(@AuthenticationPrincipal UUID owner, @PathVariable long number,
            @RequestParam(defaultValue = "0") int offset, @RequestParam(defaultValue = "20") int limit) {
        var id = conversations.byNumber(owner, number).getId();
        return map(tasks.list(owner, id, new PageRequest(offset, limit)), task -> TaskResponse.of(task, number));
    }

    @GetMapping("/reminders")
    Page<Reminder> reminders(@AuthenticationPrincipal UUID owner,
            @RequestParam(defaultValue = "0") int offset, @RequestParam(defaultValue = "20") int limit) {
        return reminders.list(owner, new PageRequest(offset, limit));
    }

    private static ConversationView view(Conversation value) {
        return new ConversationView(value.getNumber(), value.getTitle(), value.getCreatedAt());
    }

    private static <S, T> Page<T> map(Page<S> page, Function<S, T> mapper) {
        return new Page<>(page.getItems().stream().map(mapper).toList(), page.getOffset(), page.isHasMore());
    }
}
