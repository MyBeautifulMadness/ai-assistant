package com.aiassistant.cli;

import com.aiassistant.cli.AssistantCli.CliFailure;
import com.aiassistant.interfaces.DialogCommand;
import com.aiassistant.interfaces.MemoryCommand;
import com.aiassistant.contracts.common.Page;
import com.aiassistant.contracts.memory.MemoryService.Fact;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.aiassistant.cli.AssistantCli.formatError;
import static com.aiassistant.cli.AssistantCli.paged;

final class InteractiveChat {
    @FunctionalInterface
    interface Api {
        JsonNode request(String path, JsonNode body, UUID key) throws IOException, InterruptedException;
    }

    private static final String HELP = """
        Просто напишите сообщение и нажмите Enter. Для текста с начальным / используйте //.
        /new [название]    Создать и выбрать диалог
        /new #vkr Тесты     Диалог с памятью проекта #vkr
        /conversations     Показать диалоги, включая Telegram
        /use номер         Выбрать диалог
        /rename № название Переименовать диалог
        /delete номер      Удалить диалог с подтверждением
        /history           Показать переписку
        /tasks             Показать задачи текущего диалога
        /status [№|UUID]   Проверить задачу и получить ответ (по умолчанию последнюю)
        /reminders         Показать напоминания
        /progress [страница] — журнал проекта
        /progress done|file|decision|issue|next текст — добавить запись
        /memory [страница] Показать общую память
        /forget номер      Удалить факт с подтверждением
        /model             Показать модель, способ подключения и эмбеддинги
        /context [номер]   Состав последнего запроса и расход токенов за диалог
        /cost [ГГГГ-ММ-ДД] Токены, расходы и кэш за день по моделям и типам задач
        /budget            Расходы, резерв владельца и темп фоновой работы
        /limits            Остаток подписки Codex на 5 часов и неделю
        /host              Состояние сервисов после сна
        /help              Показать команды
        /exit              Выйти из чата""";

    private final Api api;
    private final BufferedReader input;
    private final PrintWriter out;
    private final List<UUID> tasks = new ArrayList<>();
    private Long selected;
    private UUID lastTask;

    InteractiveChat(Api api, BufferedReader input, PrintWriter out) {
        this.api = api;
        this.input = input;
        this.out = out;
    }

    void run() throws IOException, InterruptedException {
        out.println("Чат с ассистентом. Напишите сообщение или выберите диалог через /conversations.");
        out.println("/help — команды    /exit — выход");
        while (true) {
            out.print("Вы > ");
            out.flush();
            String line = input.readLine();
            // Windows PowerShell may prefix piped UTF-8 input with a byte order mark.
            if (line != null && line.startsWith("\uFEFF")) {
                line = line.substring(1);
            }
            if (line == null || line.strip().equals("/exit")) {
                out.println("Чат закрыт.");
                out.flush();
                return;
            }
            if (line.isBlank()) continue;
            try {
                handle(line.strip());
            } catch (CliFailure e) {
                out.println("Ошибка: " + e.getMessage());
            } catch (IOException e) {
                out.println("Нет ответа от сервера. Проверьте запуск бэкенда и соединение.");
            }
        }
    }

    private void handle(String line) throws IOException, InterruptedException {
        if (!line.startsWith("/") || line.startsWith("//")) {
            send(line.startsWith("//") ? line.substring(1) : line);
            return;
        }
        String[] parts = line.split("\\s+", 2);
        String arg = parts.length == 1 ? "" : parts[1];
        switch (parts[0]) {
            case "/start", "/help" -> out.println(HELP);
            case "/model" -> out.println(api.request("model", null, null).path("text").asText("Нет данных о модели."));
            case "/context" -> context(arg);
            case "/progress" -> {
                if (selected == null) throw new CliFailure("Выберите проектный диалог через /use или /new #vkr Разработка.");
                String path = "conversations/" + selected + "/progress";
                if (arg.isEmpty() || arg.matches("[0-9]{1,9}")) {
                    if (!arg.isEmpty()) path += "?page=" + arg;
                    out.println(selectedRequest(path, null, null).path("text").asText());
                } else {
                    var body = JsonNodeFactory.instance.objectNode().put("text", arg);
                    out.println(selectedRequest(path, body, UUID.randomUUID()).path("text").asText());
                }
            }
            case "/cost" -> out.println(api.request(AssistantCli.costPath(arg), null, null).path("text").asText("Нет данных о расходах."));
            case "/budget" -> out.println(api.request("budget", null, null).path("text").asText("Нет данных о бюджете."));
            case "/limits" -> out.println(api.request("limits", null, null).path("text").asText("Нет данных о лимитах."));
            case "/host" -> out.println(api.request("host", null, null).path("text").asText("Нет данных о сервере."));
            case "/new" -> create(arg.isEmpty() ? "CLI" : arg);
            case "/conversations" -> list("conversations", arg);
            case "/tasks" -> list("tasks", arg);
            case "/history" -> list("messages", arg);
            case "/reminders" -> list("reminders", arg);
            case "/memory", "/forget" -> memoryCommand(parts[0], arg);
            case "/use", "/rename", "/delete" -> dialog(parts[0], arg);
            case "/status" -> {
                UUID id = arg.isEmpty() ? lastTask : resolve(arg, tasks, "/tasks");
                if (id == null) throw new CliFailure("Выберите задачу через /tasks или укажите её UUID.");
                show(api.request("tasks/" + id, null, null));
            }
            default -> out.println("Неизвестная команда. Введите /help.");
        }
    }

    private void context(String arg) throws IOException, InterruptedException {
        long number;
        try {
            number = DialogCommand.contextNumber(arg, selected);
        } catch (IllegalArgumentException invalid) {
            throw new CliFailure(invalid.getMessage());
        }
        String path = "conversations/" + number + "/context";
        var report = selected != null && number == selected
                ? selectedRequest(path, null, null) : api.request(path, null, null);
        out.println(report.path("text").asText("Нет данных о контексте."));
    }

    private void memoryCommand(String command, String arg) throws IOException, InterruptedException {
        try {
            if (command.equals("/memory")) {
                int offset = MemoryCommand.offset(arg);
                var page = api.request(paged("memory", offset, MemoryCommand.PAGE_SIZE), null, null);
                var facts = new ArrayList<Fact>();
                for (var item : page.path("items")) {
                    facts.add(new Fact(item.path("number").asLong(), item.path("text").asText(), item.path("project").asText("")));
                }
                out.println(MemoryCommand.list(new Page<>(facts, offset, page.path("hasMore").asBoolean())));
                return;
            }
            var action = MemoryCommand.parseForget(arg);
            String path = "memory/" + action.number();
            if (!action.confirmed()) {
                var fact = api.request(path, null, null);
                out.println(MemoryCommand.confirmation(new Fact(action.number(), fact.path("text").asText(), fact.path("project").asText(""))));
                return;
            }
            api.request(path + "/forget?confirm=true", JsonNodeFactory.instance.objectNode(), null);
            out.println(MemoryCommand.deleted(action.number()));
        } catch (IllegalArgumentException invalid) {
            throw new CliFailure(invalid.getMessage());
        }
    }

    private void create(String title) throws IOException, InterruptedException {
        var data = JsonNodeFactory.instance.objectNode().put("title", title);
        select(api.request("conversations", data, null));
    }

    private void dialog(String command, String arg) throws IOException, InterruptedException {
        DialogCommand action;
        try {
            action = DialogCommand.parse(command, arg);
        } catch (IllegalArgumentException invalid) {
            throw new CliFailure(invalid.getMessage());
        }
        String path = "conversations/" + action.number();
        switch (command) {
            case "/use" -> select(api.request(path, null, null));
            case "/rename" -> {
                var data = JsonNodeFactory.instance.objectNode().put("title", action.title());
                var result = api.request(path + "/rename", data, null);
                out.println("Диалог №" + action.number() + " переименован в «" + result.path("title").asText() + "».");
            }
            case "/delete" -> {
                if (!action.confirmed()) {
                    out.println(action.confirmation(api.request(path, null, null).path("title").asText()));
                    return;
                }
                api.request(path + "/delete?confirm=true", JsonNodeFactory.instance.objectNode(), null);
                if (selected != null && selected == action.number()) clearSelection();
                out.println("Диалог №" + action.number() + " удалён.");
            }
        }
    }

    private void clearSelection() {
        selected = null;
        lastTask = null;
        tasks.clear();
    }

    private void select(JsonNode dialog) {
        long number = numberOf(dialog);
        clearSelection();
        selected = number;
        out.println("Выбран диалог №" + number + " «" + dialog.path("title").asText() + "».");
    }

    private static long numberOf(JsonNode dialog) {
        long number = dialog.path("number").asLong();
        if (number <= 0) throw new CliFailure("Нет номера диалога. Обновите бэкенд.");
        return number;
    }

    private void send(String text) throws IOException, InterruptedException {
        if (selected == null) create("CLI");
        var data = JsonNodeFactory.instance.objectNode().put("text", text);
        UUID key = UUID.randomUUID();
        JsonNode task;
        try {
            task = selectedRequest("conversations/" + selected + "/tasks", data, key);
        } catch (IOException e) {
            out.println("Проверьте /tasks перед повтором. Ключ отправки " + key);
            throw e;
        }
        lastTask = idOf(task);
        long start = System.nanoTime();
        boolean announced = false;
        while (pending(task)) {
            if (!announced) {
                out.println("Жду ответ…");
                out.flush();
                announced = true;
            }
            if (System.nanoTime() - start >= Duration.ofMinutes(1).toNanos()) {
                out.println("Задача " + lastTask + " ещё выполняется. Проверьте её через /status.");
                return;
            }
            Thread.sleep(1000);
            task = api.request("tasks/" + lastTask, null, null);
        }
        show(task);
    }

    private JsonNode selectedRequest(String path, JsonNode body, UUID key) throws IOException, InterruptedException {
        try {
            return api.request(path, body, key);
        } catch (CliFailure failure) {
            if (failure.status != 404) throw failure;
            clearSelection();
            throw new CliFailure("Диалог больше недоступен. Выберите другой через /use или создайте новый через /new.");
        }
    }

    private static boolean pending(JsonNode task) {
        String status = task.path("status").asText();
        return status.equals("QUEUED") || status.equals("RUNNING");
    }

    private void show(JsonNode task) {
        switch (task.path("status").asText()) {
            case "SUCCEEDED" -> out.println("Ассистент > " + task.path("answer").asText());
            case "FAILED" -> out.println("Ошибка задачи: " + formatError(task.path("error"), "Нет описания"));
            case "QUEUED" -> out.println("Задача в очереди.");
            case "RUNNING" -> out.println("Задача выполняется.");
            default -> throw new CliFailure("Некорректный статус задачи.");
        }
    }

    private void list(String kind, String arg) throws IOException, InterruptedException {
        String path = kind;
        String command = "/" + kind;
        if (kind.equals("tasks") || kind.equals("messages")) {
            if (selected == null) throw new CliFailure("Сначала выберите диалог через /use или /new.");
            path = "conversations/" + selected + "/" + kind;
            if (kind.equals("messages")) command = "/history";
        }
        int offset;
        try {
            offset = arg.isEmpty() ? 0 : Integer.parseUnsignedInt(arg);
            if (offset < 0) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            throw new CliFailure("Укажите смещение от нуля или введите " + command + " без аргументов.");
        }
        String query = paged(path, offset, 20);
        var page = kind.equals("tasks") || kind.equals("messages")
                ? selectedRequest(query, null, null) : api.request(query, null, null);
        var items = page.path("items");
        if (!items.isArray()) throw new CliFailure("Сервер не вернул список.");
        if (kind.equals("tasks")) tasks.clear();
        if (items.isEmpty()) out.println("Список пуст.");
        for (var item : items) {
            switch (kind) {
                case "conversations" -> {
                    long number = numberOf(item);
                    out.printf("%d. %s%s%n", number, item.path("title").asText(),
                            selected != null && selected == number ? "  ← текущий" : "");
                }
                case "tasks" -> {
                    UUID id = idOf(item);
                    tasks.add(id);
                    if (lastTask == null && offset == 0) lastTask = id;
                    out.printf("%d. %s  %s  %s%n", tasks.size(), item.path("source").asText(),
                            item.path("status").asText(), id);
                }
                case "messages" -> out.println(("USER".equals(item.path("role").asText())
                        ? "Вы > " : "Ассистент > ") + item.path("content").asText());
                case "reminders" -> out.printf("%s  %s  %s%n", item.path("status").asText(),
                        item.path("nextAt").asText(""), item.path("text").asText());
            }
        }
        if (!items.isEmpty() && kind.equals("conversations")) out.println("Выбрать диалог → /use " + numberOf(items.get(0)));
        if (!tasks.isEmpty() && kind.equals("tasks")) out.println("Открыть задачу → /status 1");
        if (page.path("hasMore").asBoolean()) out.println("Дальше → " + command + " " + (offset + items.size()));
    }

    private static UUID resolve(String arg, List<UUID> choices, String command) {
        try {
            if (arg.length() == 36) return UUID.fromString(arg);
            int index = Integer.parseInt(arg);
            if (index >= 1 && index <= choices.size()) return choices.get(index - 1);
        } catch (IllegalArgumentException ignored) {
            // Show the same hint for malformed UUIDs and invalid menu numbers.
        }
        throw new CliFailure("Укажите UUID или номер из списка " + command + ".");
    }

    private static UUID idOf(JsonNode value) {
        try {
            return UUID.fromString(value.path("id").asText());
        } catch (IllegalArgumentException e) {
            throw new CliFailure("Сервер не вернул корректный ID.");
        }
    }
}
