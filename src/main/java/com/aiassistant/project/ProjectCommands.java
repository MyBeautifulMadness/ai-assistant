package com.aiassistant.project;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.PageRequest;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Set;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.regex.Pattern;

/** The chat clients share exactly one command grammar, authorization boundary and renderer. */
@Service
public class ProjectCommands {
    public static final String HELP = """
            Проект
            /project — состояние, синхронизация и решения
            /devlog [дата] — дневник проекта и публикации, например /devlog 2026-12-30
            /progress [номер] — планировщик, препятствия и разбор
            /questions [номер задачи] — вопросы владельцу
            /answer 7 ответ — вариант или свой текст для вопроса №7
            /analysis 4 [страница] — документ по задаче
            /diagram 4 [страница] — схема работ и критериев Mermaid
            /revise 4 — разрешить доработку старого плана с замечаниями (до 4 вызовов)
            /revise 4 2 — адресно исправить К2 задачи №4 после двух попыток, с подтверждением
            /review 4 [страница] — независимое ревью плана
            /rereview 4 — повторное ревью без правки плана, с подтверждением
            /pr 4 — публикация, CI, покрытие и решение по слиянию
            /codereview 4 [страница] — результаты ревью кода Astra
            /changes 4 — локальные коммиты и проверки разработчика
            /refocus 4 путь — вернуть фрагмент или пропущенный файл целиком, с подтверждением
            /estimate 4 — прогноз затрат на разработку
            /backlog [страница] — задачи GitHub
            /ideas [страница] и /idea 1 — предложения агента
            /accept 1 — создать Issue и одобрить с подтверждением
            /decline 1 — отклонить предложение с подтверждением
            /issue 4 — карточка и критерии
            /approve 4 или /approve 1-5 — одобрить с подтверждением
            /reject 4 — отклонить с подтверждением
            /sync — обновить из GitHub
            /pause и /resume — приостановить или разрешить новые шаги проекта""";
    private static final Set<String> COMMANDS = Set.of("/project", "/backlog", "/issue", "/approve",
            "/reject", "/sync", "/pause", "/resume", "/progress", "/analysis", "/diagram", "/review", "/rereview",
            "/estimate", "/revise", "/questions", "/answer", "/changes", "/refocus", "/codereview", "/pr", "/devlog",
            "/ideas", "/idea", "/accept", "/decline");
    private static final Pattern RANGE = Pattern.compile("([1-9][0-9]{0,9})(?:-([1-9][0-9]{0,9}))?(?:\\s+([0-9]{6}))?");
    private static final int PAGE_SIZE = 12;
    private static final int MAX_BATCH = 20;
    private final ProjectService project;
    private final ProjectControls controls;
    private final ProjectProgress progress;
    private final ProjectQuestions questions;
    private final ProjectDevlog devlog;
    private final ProjectDelivery delivery;
    private final ProjectIdeas ideas;
    private final DateTimeFormatter time;

    ProjectCommands(ProjectService project, ProjectControls controls, ProjectProgress progress, ProjectQuestions questions,
            ProjectDevlog devlog, ProjectDelivery delivery, ProjectIdeas ideas, @Value("${assistant.budget.zone}") String zone) {
        this.ideas=ideas;
        this.devlog=devlog;
        this.delivery=delivery;
        this.progress = progress;
        this.questions = questions;
        this.project = project;
        this.controls = controls;
        time = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss").withZone(ZoneId.of(zone));
    }

    public static boolean recognizes(String name) { return COMMANDS.contains(name); }

    public String cli(UUID owner, String input) {
        return execute(owner, input, null);
    }

    public String telegram(UUID owner, String input, long update) {
        return execute(owner, input, update);
    }

    private String execute(UUID owner, String input, Long update) {
        if (input == null || input.length() > (input.startsWith("/answer ") ? 850 : input.startsWith("/refocus ") ? 200 : 128)) {
            return "Проверьте длину команды проекта. Список — /help.";
        }
        String[] parts = input.strip().split("\\s+", 2);
        String cmd = parts[0];
        String arg = parts.length == 1 ? "" : parts[1];
        if (!recognizes(cmd)) return "Неизвестная команда проекта. Список — /help.";
        try {
            var request = new ProjectControls.Request(owner, project.check(owner), update);
            return switch (cmd) {
                case "/backlog" -> backlog(owner, arg);
                case "/ideas", "/idea", "/accept", "/decline" -> ideas.command(request,cmd,arg);
                case "/pr" -> delivery.show(owner,request.repository(),positive(arg));
                case "/devlog" -> devlog.show(owner,request.repository(),arg);
                case "/progress" -> progress.show(owner, arg.isBlank() ? null : positive(arg), time);
                case "/questions" -> questions.list(request, arg.isBlank() ? null : positive(arg));
                case "/changes" -> progress.changes(owner, positive(arg));
                case "/refocus" -> {
                    var args=arg.split("\\s+");
                    if (args.length<2 || args.length>3 || (args.length==3 && !args[2].matches("[1-9][0-9]{5}")))
                        yield "Формат команды · /refocus номер_задачи путь [код].";
                    yield controls.refocus(request,positive(args[0]),args[1],args.length==3 ? positive(args[2]) : null);
                }
                case "/answer" -> questions.answer(request, arg);
                case "/analysis", "/diagram", "/review", "/codereview", "/estimate" -> artifact(owner, cmd, arg);
                case "/revise" -> revise(request, arg);
                case "/rereview" -> {
                    var args = arg.split("\\s+");
                    if (arg.isBlank() || args.length > 2 || (args.length == 2 && !args[1].matches("[1-9][0-9]{5}"))) {
                        yield "Для повторного ревью — /rereview номер_задачи [код].";
                    }
                    yield controls.rereview(request, positive(args[0]), args.length == 2 ? positive(args[1]) : null);
                }
                case "/issue" -> issue(owner, arg);
                case "/approve", "/reject" -> decide(request, cmd, arg);
                default -> {
                    if (!arg.isBlank()) yield "Команда " + cmd + " используется без аргументов.";
                    yield switch (cmd) {
                        case "/project" -> status(project.status(owner));
                        case "/sync" -> {
                            project.requestSync(owner);
                            yield "Синхронизация с GitHub запущена. Результат появится в /project.";
                        }
                        case "/pause", "/resume" -> controls.pause(request, cmd.equals("/pause"));
                        default -> throw new IllegalStateException();
                    };
                }
            };
        } catch (ContractException ex) {
            return switch (ex.getError().getCode()) {
                case NOT_FOUND -> "Проект не настроен. Укажите PROJECT_GITHUB_REPOSITORY и перезапустите сервер.";
                case CONFLICT -> "Синхронизация уже идёт. Проверьте /project.";
                case RATE_LIMITED -> "Достигнут лимит GitHub. Дождитесь следующей синхронизации.";
                case INTERRUPTED -> "Сервер останавливается. Повторите команду позднее.";
                default -> throw ex;
            };
        } catch (NumberFormatException | ArithmeticException e) {
            return "Проверьте номер. Примеры — /issue 4, /backlog 2, /approve 1-5, /analysis 4.";
        }
    }

    private String revise(ProjectControls.Request request, String arg) {
        var args = arg.split("\\s+");
        if (args.length == 1) return controls.revise(request, positive(arg));
        if (args.length > 3 || (args.length == 3 && !args[2].matches("[1-9][0-9]{5}"))) {
            return "Для адресной правки — /revise номер_задачи номер_критерия [код].";
        }
        return controls.target(request, positive(args[0]), positive(args[1]),
                args.length == 3 ? positive(args[2]) : null);
    }

    private String artifact(UUID owner, String cmd, String arg) {
        String[] parts = arg.split("\\s+", 2);
        int number = positive(parts[0]);
        int page = parts.length == 1 ? 1 : positive(parts[1]);
        boolean code = "/codereview".equals(cmd);
        var files = code ? null : project.artifacts(owner, number);
        String text = code ? progress.codeReview(owner,number) : files == null ? null : switch (cmd) {
            case "/review" -> files.review();
            case "/estimate" -> files.estimate();
            case "/diagram" -> files.diagram();
            default -> files.markdown();
        };
        if (text == null) return "Артефакт ещё недоступен. Проверьте /progress " + number + ".";
        int start = 0;
        for (int i = 1; start < text.length(); i++) {
            int end = Math.min(start + 3500, text.length());
            if (end < text.length()) {
                int line = text.lastIndexOf('\n', end - 1);
                if (line > start + 1400) end = line + 1;
                else if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
            }
            if (i == page) return text.substring(start, end)
                    + (end == text.length() ? "" : "\n\nПродолжение · " + cmd + " " + number + " " + (i + 1));
            start = end;
        }
        return "Такой страницы нет. Начало — " + cmd + " " + number;
    }

    private String status(ProjectService.Status s) {
        String sync = s.lastSuccessAt() == null ? "ещё нет" : time.format(s.lastSuccessAt()) + " · " + time.getZone();
        return "Проект · " + s.repository()
                + "\n" + (s.paused() ? "На паузе · /resume" : "Пауза снята · /pause")
                + "\nОткрыто " + s.open() + " · закрыто " + s.closed()
                + "\nНа рассмотрении " + s.proposed() + " · одобрено " + s.approved() + " · отклонено " + s.rejected()
                + "\nКритериев " + s.criteria() + " · зависимостей " + s.dependencies()
                + (s.missing() == 0 ? "" : "\nНет в последней выдаче GitHub · " + s.missing())
                + "\nПоследнее обновление · " + sync
                + (s.syncing() ? "\nИдёт синхронизация…" : "")
                + (s.lastError() == null ? "" : "\nОшибка обновления · " + s.lastError() + ". Данные могли устареть.")
                + "\n/backlog — задачи · /ideas — предложения · /progress — планировщик · /sync — обновить";
    }

    private String backlog(UUID owner, String arg) {
        int page = arg.isBlank() ? 1 : positive(arg);
        var list = project.issues(owner, new PageRequest(Math.multiplyExact(page - 1, PAGE_SIZE), PAGE_SIZE));
        if (list.getItems().isEmpty()) return page == 1 ? "Бэклог пуст. Проверьте /project и /sync."
                : "На этой странице нет задач. Вернуться — /backlog.";
        var text = new StringBuilder("Задачи GitHub · стр. ").append(page);
        for (var entry : list.getItems()) {
            JsonNode data = entry.details();
            text.append("\n\n№").append(entry.number()).append(" · ").append(clean(data.path("title").asText(), 100))
                    .append("\n").append(state(entry)).append(" · ред. ").append(entry.revision());
            if (data.hasNonNull("priority")) text.append(" · ").append(clean(data.get("priority").asText(), 12));
            if (data.has("milestone")) text.append(" · ").append(clean(data.at("/milestone/title").asText(), 38));
        }
        if (list.isHasMore()) text.append("\n\nДалее — /backlog ").append(page + 1);
        return text.append("\n\n/issue номер — подробности").toString();
    }

    private String issue(UUID owner, String arg) {
        if (arg.isBlank()) return "Укажите номер GitHub, например /issue 4.";
        ProjectService.Entry entry;
        try {
            entry = project.issue(owner, positive(arg));
        } catch (ContractException e) {
            if (e.getError().getCode() == ErrorCode.NOT_FOUND) return "Задача не найдена. Проверьте /backlog.";
            throw e;
        }
        JsonNode data = entry.details();
        var deps = new StringJoiner(", ");
        data.path("blockedBy").forEach(value -> deps.add("№" + value.asInt()));
        var text = new StringBuilder("№").append(entry.number()).append(" · ").append(clean(data.path("title").asText(), 150))
                .append("\n").append(state(entry)).append(" · ред. ").append(entry.revision())
                .append("\n").append(clean(data.at("/milestone/title").asText("Без этапа"), 80))
                .append(" · ").append(clean(data.path("priority").asText("Без приоритета"), 20))
                .append("\nЗависимости · ").append(deps.length() == 0 ? "нет" : clean(deps.toString(), 260))
                .append("\nКритериев · ").append(data.path("criteria").size()).append("\n");
        var description = new StringBuilder();
        for (String line : data.path("body").asText().lines().toList()) {
            if (line.startsWith("[Замысел игры](")) continue;
            if (line.isBlank() || line.startsWith("**" + data.path("code").asText() + "** · ")) continue;
            if (line.startsWith("## ")) description.append('\n');
            description.append(clean(line.replaceFirst("^## ", "").replaceFirst("^- \\[ ] ", "☐ ")
                    .replaceFirst("^- \\[[xX]] ", "☑ "), 3000)).append('\n');
            if (description.length() > 3000) break;
        }
        if (!description.isEmpty()) text.append(shorten(description.toString(), 3000)).append('\n');
        text.append('\n').append(entry.url());
        if (!closed(entry)) text.append("\n/approve ").append(entry.number()).append(" · /reject ").append(entry.number());
        return text.toString();
    }

    private String decide(ProjectControls.Request request, String cmd, String arg) {
        var match = RANGE.matcher(arg);
        if (!match.matches()) return "Укажите номер или диапазон, например " + cmd + " 4 или " + cmd + " 1-5.";
        int first = positive(match.group(1));
        int last = match.group(2) == null ? first : positive(match.group(2));
        if (first > last || last - first >= MAX_BATCH) return "Выберите до " + MAX_BATCH + " номеров по возрастанию.";
        Integer code = match.group(3) == null ? null : Integer.valueOf(match.group(3));
        boolean approve = cmd.equals("/approve");
        var result = controls.decide(request, approve ? "APPROVED" : "REJECTED", first, last, code);
        if (result.problem() != null) return result.problem();
        String range = first == last ? "" + first : first + "-" + last;
        if (result.code() == null) {
            return (approve ? "Одобрено" : "Отклонено") + " · №" + range + ". Изменено задач — " + result.changed()
                    + (approve ? ". Запуск зависит от планировщика и готовности зависимостей." : ". Issue в GitHub остаётся открытой.");
        }
        var preview = new StringBuilder(approve ? "Одобрить" : "Отклонить").append(" · ").append(request.repository());
        for (var item : result.items()) {
            preview.append("\n№").append(item.number()).append(" · ред. ").append(item.revision())
                    .append(" · ").append(decision(item.decision())).append(" · ").append(clean(item.title(), 100));
        }
        if (approve) preview.append("\n\nПосле подтверждения планировщик сможет запустить анализ, ревью и до двух циклов доработки с расходом квоты.");
        return preview + "\n\nПроверьте требования через /issue номер. Для подтверждения в течение 10 минут отправьте здесь"
                + "\n" + cmd + " " + range + " " + result.code();
    }

    static int positive(String text) {
        if (!text.matches("[1-9][0-9]{0,9}")) throw new NumberFormatException();
        return Integer.parseInt(text);
    }

    private static boolean closed(ProjectService.Entry entry) {
        return entry.details().path("state").asText().equals("closed");
    }

    private static String state(ProjectService.Entry entry) {
        return closed(entry) ? "Закрыта в GitHub" : decision(entry.decision());
    }

    private static String decision(String decision) {
        return switch (decision) {
            case "APPROVED" -> "Одобрено";
            case "REJECTED" -> "Отклонено";
            default -> "На рассмотрении";
        };
    }

    static String clean(String value, int max) {
        return shorten(value.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]+", " ").strip(), max);
    }

    static String shorten(String text, int max) {
        if (text.length() <= max) return text;
        int end = Character.isHighSurrogate(text.charAt(max - 1)) ? max - 1 : max;
        return text.substring(0, end) + "…";
    }
}
