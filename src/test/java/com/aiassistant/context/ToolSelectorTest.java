package com.aiassistant.context;

import com.aiassistant.contracts.llm.Message;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.contracts.llm.ToolCall;
import com.aiassistant.contracts.memory.StoredMessage;
import com.aiassistant.contracts.tool.ToolDefinition;
import com.aiassistant.contracts.tool.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ToolSelectorTest {
    private final ObjectMapper json = new ObjectMapper();
    private final UUID task = UUID.randomUUID();
    private final UUID conversation = UUID.randomUUID();
    private final ToolDefinition loader = new RequestTools(json,
            new DefaultListableBeanFactory().getBeanProvider(ToolRegistry.class)).definition();
    private final List<ToolDefinition> tools = definitions();

    private List<ToolDefinition> definitions() {
        var items = new ArrayList<ToolDefinition>();
        items.add(loader);
        for (String name : List.of("remember", "execute_shell", "web_search", "read_file", "list_directory", "edit_file",
                "write_file", "search_files", "directory_tree", "load_instructions", "load_skill", "github_search",
                "mcp_github_list_branches", "mcp_github_list_commits", "mcp_other_echo", "personal_calendar_list",
                "external_calendar_list", "create_reminder", "list_reminders", "cancel_reminder")) {
            items.add(new ToolDefinition(name, "description", json.createObjectNode().put("type", "object")));
        }
        return items;
    }

    private StoredMessage row(UUID ownerTask, int index, Message message) {
        return new StoredMessage(UUID.randomUUID(), conversation, ownerTask, index + 1, index, message, Instant.now());
    }

    private StoredMessage prompt(String text) {
        return row(task, 0, new Message(Role.USER, text, List.of(), null));
    }

    private List<String> selected(StoredMessage... rows) {
        return ToolSelector.select(tools, List.of(rows), task, json).selected().stream().map(ToolDefinition::getName).toList();
    }

    @Test
    void unrelatedGameDesignDoesNotLoadShellOrProjectSkills() {
        assertThat(selected(prompt("Придумай навыки для команды героев и ветки прокачки.")))
                .containsExactly("request_tools");
        assertThat(selected(prompt("Запомни имя персонажа"))).containsExactly("remember", "request_tools");
        assertThat(selected(prompt("Напомни о встрече и проверь календарь")))
                .contains("create_reminder", "personal_calendar_list").doesNotContain("execute_shell", "write_file");
        assertThat(selected(prompt("Search the web for historical sources"))).containsExactly("web_search", "request_tools");
        assertThat(selected(prompt("Используй навык подготовки отчёта"))).contains("load_skill", "load_instructions");
    }

    @Test
    void fileEditingLoadsItsPrerequisitesAndCanBeCombinedWithTests() {
        assertThat(selected(prompt("Исправь battle.gd и запусти тесты")))
                .contains("edit_file", "write_file", "read_file", "execute_shell", "load_instructions")
                .doesNotContain("remember", "web_search");
        assertThat(selected(prompt("Покажи содержимое папки"))).contains("list_directory")
                .doesNotContain("write_file", "edit_file", "execute_shell");
        assertThat(selected(prompt("edit_file"))).containsExactlyInAnyOrder("read_file", "edit_file", "load_instructions", "request_tools");
    }

    @Test
    void discoversExternalToolsByNameAndKeepsTheOriginalSchemaImmutable() {
        assertThat(selected(prompt("Вызови mcp_other_echo"))).containsExactly("mcp_other_echo", "request_tools");
        assertThat(selected(prompt("Покажи ветки GitHub"))).contains("mcp_github_list_branches", "github_search")
                .doesNotContain("mcp_other_echo");
        assertThat(selected(prompt("Вызови mcp_github_list_branches"))).containsExactly("mcp_github_list_branches", "request_tools");
        assertThat(selected(prompt("List the available tools"))).hasSize(tools.size() - 1).doesNotContain("request_tools");
        assertThat(loader.getParameters().at("/properties/names/items/enum").isMissingNode()).isTrue();
    }

    @Test
    void reconstructsRequestsOnResumeWithoutTrustingFilesOrPriorTasks() {
        var original = prompt("Продолжи");
        String enabled = "{\"status\":\"SUCCESS\",\"data\":{\"enabled\":[\"execute_shell\"]}}";
        var tool = new Message(Role.TOOL, enabled, List.of(), "id");
        var ask = new Message(Role.ASSISTANT, null, List.of(new ToolCall("id", "request_tools", "{\"names\":[\"execute_shell\"]}")), null);
        var read = new Message(Role.ASSISTANT, null, List.of(new ToolCall("id", "read_file", "{}")), null);
        var other = UUID.randomUUID();
        assertThat(selected(original, row(task, 1, ask), row(task, 2, tool))).contains("execute_shell");
        assertThat(selected(row(other, 1, ask), row(other, 2, tool), original)).containsExactly("request_tools");
        assertThat(selected(original, row(task, 1, read), row(task, 2, tool))).containsExactly("read_file", "request_tools");
        var error = new Message(Role.TOOL, enabled.replace("SUCCESS", "ERROR"), List.of(), "id");
        assertThat(selected(original, row(task, 1, ask), row(task, 2, error))).containsExactly("request_tools");
        assertThat(selected(original, row(task, 1, ask))).containsExactly("request_tools");
    }
}
