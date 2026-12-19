package com.aiassistant.interfaces.api;

import com.aiassistant.contracts.common.Page;
import com.aiassistant.contracts.common.PageRequest;
import com.aiassistant.contracts.memory.Conversation;
import com.aiassistant.contracts.memory.ConversationService;
import com.aiassistant.contracts.reminder.Reminder;
import com.aiassistant.contracts.reminder.ReminderService;
import com.aiassistant.contracts.task.Channel;
import com.aiassistant.contracts.task.SubmitTaskRequest;
import com.aiassistant.contracts.task.TaskService;
import com.aiassistant.contracts.task.TaskView;
import com.aiassistant.gateway.ModelInfoService;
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

import java.util.UUID;
import java.util.function.Function;

@RestController
@RequestMapping("/api/v1")
class AssistantController {
    private final ConversationService conversations;
    private final TaskService tasks;
    private final ReminderService reminders;
    private final ModelInfoService models;

    AssistantController(ConversationService conversations, TaskService tasks, ReminderService reminders, ModelInfoService models) {
        this.conversations = conversations;
        this.tasks = tasks;
        this.reminders = reminders;
        this.models = models;
    }

    @GetMapping("/model")
    ModelInfoService.Info model() {
        return models.current();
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

    @GetMapping("/conversations/{id}/messages")
    Page<MessageView> messages(@AuthenticationPrincipal UUID owner, @PathVariable UUID id,
            @RequestParam(defaultValue = "0") int offset, @RequestParam(defaultValue = "20") int limit) {
        return map(conversations.history(owner, id, new PageRequest(offset, limit)), message ->
            new MessageView(message.getId(), message.getTaskId(), message.getSequence(),
                message.getMessage().getRole(), message.getMessage().getContent(), message.getCreatedAt()));
    }

    @PostMapping("/conversations/{id}/tasks")
    @ResponseStatus(HttpStatus.ACCEPTED)
    TaskView submit(@AuthenticationPrincipal UUID owner, @PathVariable UUID id,
            @RequestHeader("Idempotency-Key") UUID key, @RequestBody SubmitTaskBody body) {
        return tasks.submit(owner, new SubmitTaskRequest(id, body.getText(), Channel.CLI, key.toString()));
    }

    @GetMapping("/tasks/{id}")
    TaskView task(@AuthenticationPrincipal UUID owner, @PathVariable UUID id) {
        return tasks.get(owner, id);
    }

    @GetMapping("/conversations/{id}/tasks")
    Page<TaskView> tasks(@AuthenticationPrincipal UUID owner, @PathVariable UUID id,
            @RequestParam(defaultValue = "0") int offset, @RequestParam(defaultValue = "20") int limit) {
        return tasks.list(owner, id, new PageRequest(offset, limit));
    }

    @GetMapping("/reminders")
    Page<Reminder> reminders(@AuthenticationPrincipal UUID owner,
            @RequestParam(defaultValue = "0") int offset, @RequestParam(defaultValue = "20") int limit) {
        return reminders.list(owner, new PageRequest(offset, limit));
    }

    private static ConversationView view(Conversation value) {
        return new ConversationView(value.getId(), value.getTitle(), value.getCreatedAt());
    }

    private static <S, T> Page<T> map(Page<S> page, Function<S, T> mapper) {
        return new Page<>(page.getItems().stream().map(mapper).toList(), page.getOffset(), page.isHasMore());
    }
}
