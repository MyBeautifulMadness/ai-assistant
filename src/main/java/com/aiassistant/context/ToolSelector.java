package com.aiassistant.context;

import com.aiassistant.contracts.llm.Role;
import com.aiassistant.contracts.memory.StoredMessage;
import com.aiassistant.contracts.tool.ToolDefinition;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** Select only from the registry snapshot for this task, with no additional inference. */
final class ToolSelector {
    record Plan(List<ToolDefinition> catalog, List<ToolDefinition> selected, boolean enabled) {}

    private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{N}_-]+");
    private static final Pattern INVENTORY = Pattern.compile(
            "доступн\\p{L}* инструмент|список (?:всех )?инструмент|какие (?:у тебя есть )?инструмент|все инструменты|list (?:the )?(?:available |all )?tools");
    private static final Pattern FILES = Pattern.compile(
            "файл|папк|каталог|директори|рабоч\\p{L}* област|структур\\p{L}* проекта|workspace|\\b(?:files?|folder|directory|codebase)\\b|\\.(?:gd|tscn|md|txt|json|java|py|log|yml|cs|js|ts)\\b");
    private static final Pattern WRITE = Pattern.compile(
            "созда[йт]|сохрани|запиши|записать|исправ|измени|обнови|отредакт|допиши|внеси|реализуй|\\b(?:create|save|write|edit|update|change|modify|fix|implement)\\b");
    private static final Pattern CODE = Pattern.compile(
            "скрипт|исходник|баг|ошибк|код\\b|проект|\\b(?:script|code|bug|project)\\b");
    private static final Pattern SHELL = Pattern.compile(
            "терминал|консол|выполни команд|powershell|pwsh|bash|shell|mvn\\b|pytest|запусти|выполни тест|\\brun (?:the )?(?:tests?|command|script|build)\\b");
    private static final Pattern GITHUB = Pattern.compile("гитхаб|репозитори|коммит|ветк[аиуе] (?:в |из )?репо|\\b(?:github|repo|repository|commits?|branches|branch|pull request)\\b");
    private static final Pattern WEB = Pattern.compile(
            "интернет|в сети\\b|веб[- ]?поиск|поищи в|найди (?:ссылк|источник|новост)|\\b(?:web|online|internet|google search)\\b");
    private static final Pattern REMIND = Pattern.compile("напомни|напомина|напомнить|\\bremind(?:er|ers)?\\b");
    private static final Pattern CALENDAR = Pattern.compile("календар|праздник|расписани|встреч[аиу]|\\b(?:calendar|holidays?|meetings?)\\b");
    private static final Pattern MEMORY = Pattern.compile("запомни|запиши в память|сохрани в памят|теперь (?:живу|мой|моя|меня зовут)|я переехал|\\bremember\\b|\\bmy new\\b|\\bi moved to\\b");
    private static final Pattern SKILLS = Pattern.compile(
            "(?:используй|загрузи|примени|вызови|доступные|список) (?:навык|скил)|\\bskills?\\b|agents\\.md|инструкци");
    private static final Pattern MCP = Pattern.compile("\\bmcp\\b|мсп[- ]сервер");

    static Plan select(List<ToolDefinition> definitions, List<StoredMessage> rows, UUID task, ObjectMapper json) {
        var catalog = definitions.stream().filter(tool -> !RequestTools.NAME.equals(tool.getName())).toList();
        var loader = definitions.stream().filter(tool -> RequestTools.NAME.equals(tool.getName())).findFirst();
        if (loader.isEmpty()) return new Plan(catalog, catalog, false);

        var names = new HashSet<String>();
        var requests = new HashSet<String>();
        for (var row : rows) {
            if (!task.equals(row.getTaskId())) continue;
            var message = row.getMessage();
            if (message.getRole() == Role.USER && row.getMessageIndex() == 0) {
                includeFor(message.getContent().toLowerCase(Locale.ROOT).replace('ё', 'е'), catalog, names);
            } else if (message.getRole() == Role.ASSISTANT) {
                for (var call : message.getToolCalls()) {
                    if (RequestTools.NAME.equals(call.getName())) requests.add(call.getId());
                    else names.add(call.getName());
                }
            } else if (message.getRole() == Role.TOOL && requests.remove(message.getToolCallId())) {
                // Only a completed request_tools result in this task can expand the selection on resume.
                try {
                    var result = json.readTree(message.getContent());
                    if ("SUCCESS".equals(result.path("status").asText())) {
                        result.at("/data/enabled").forEach(name -> names.add(name.asText()));
                    }
                } catch (JsonProcessingException ignored) {
                    // Ignore a malformed historic result. The model can ask for the schema again.
                }
            }
        }

        if (names.contains("edit_file") || names.contains("write_file")) {
            names.addAll(List.of("read_file", "load_instructions"));
        }
        var selected = new ArrayList<ToolDefinition>();
        var missing = new ArrayList<String>();
        for (var tool : catalog) {
            String name = tool.getName();
            if (names.contains(name) || ReadToolResult.NAME.equals(name)) selected.add(tool);
            else missing.add(name);
        }
        if (!missing.isEmpty()) selected.add(RequestTools.forMissing(loader.get(), missing.stream().sorted().toList()));
        return new Plan(catalog, List.copyOf(selected), true);
    }

    private static void includeFor(String text, List<ToolDefinition> catalog, Set<String> names) {
        boolean inventory = INVENTORY.matcher(text).find();
        boolean github = GITHUB.matcher(text).find();
        boolean mcp = MCP.matcher(text).find();
        var tokens = new HashSet<String>();
        NAME.matcher(text).results().forEach(token -> tokens.add(token.group()));
        for (var tool : catalog) {
            String name = tool.getName();
            if (inventory || tokens.contains(name.toLowerCase(Locale.ROOT))
                    || (github && (name.startsWith("github_") || name.startsWith("mcp_github_")))
                    || (mcp && !github && name.startsWith("mcp_"))) names.add(name);
        }
        boolean write = WRITE.matcher(text).find();
        if (FILES.matcher(text).find() || (write && CODE.matcher(text).find())) {
            names.addAll(List.of("read_file", "list_directory", "search_files", "directory_tree"));
            if (write) names.addAll(List.of("write_file", "edit_file"));
        }
        if (SHELL.matcher(text).find()) names.add("execute_shell");
        if (WEB.matcher(text).find()) names.add("web_search");
        if (REMIND.matcher(text).find()) names.addAll(List.of("create_reminder", "list_reminders", "cancel_reminder"));
        if (CALENDAR.matcher(text).find()) names.addAll(List.of("personal_calendar_list", "external_calendar_list"));
        if (MEMORY.matcher(text).find()) names.add("remember");
        if (SKILLS.matcher(text).find()) names.addAll(List.of("load_skill", "load_instructions"));
    }

    private ToolSelector() {}
}
