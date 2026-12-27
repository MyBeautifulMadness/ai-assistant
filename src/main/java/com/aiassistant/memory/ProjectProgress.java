package com.aiassistant.memory;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.aiassistant.contracts.common.ExecutionContext;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class ProjectProgress {
    private static final int PAGE_SIZE = 5;
    private static final Map<String, String> LABELS = Map.of(
        "done", "Готово", "file", "Файл", "decision", "Решение", "issue", "Проблема", "next", "Дальше");
    private final JdbcTemplate db;

    public ProjectProgress(JdbcTemplate db) {
        this.db = db;
    }

    private record Dialog(UUID id, String project) {}

    private Dialog dialog(UUID owner, long number) {
        var dialog = db.query("""
            SELECT id, project_key FROM conversations
            WHERE owner_id = ? AND dialog_number = ? AND deleted_at IS NULL
            """, (rs, row) -> new Dialog(rs.getObject(1, UUID.class), rs.getString(2)), owner, number)
            .stream().findFirst().orElseThrow(() -> new ContractException(
                new ErrorInfo(ErrorCode.NOT_FOUND, "Диалог не найден.", false)));
        if (dialog.project().isEmpty()) {
            throw invalid("Выберите проектный диалог через /use или создайте его через /new #vkr Разработка.");
        }
        return dialog;
    }

    @Transactional
    public String add(UUID owner, long number, String input, String requestKey) {
        var dialog = dialog(owner, number);
        var parts = input == null ? new String[0] : input.strip().split("\s+", 2);
        if (parts.length != 2 || !LABELS.containsKey(parts[0])) {
            throw invalid("Укажите done, file, decision, issue или next и текст. Пример: /progress done Создана схема БД");
        }
        String kind = parts[0];
        String text = parts[1];
        if (text.isBlank() || text.length() > 600 || text.indexOf(0) >= 0) {
            throw invalid("Укажите текст записи от 1 до 600 символов без NUL.");
        }
        int inserted = db.update("""
            INSERT INTO project_progress(owner_id, project_key, conversation_id, request_key, kind, description)
            VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (owner_id, request_key) DO NOTHING
            """, owner, dialog.project(), dialog.id(), requestKey, kind, text);
        if (inserted == 0) {
            Boolean same = db.queryForObject("""
                SELECT conversation_id = ? AND kind = ? AND description = ?
                FROM project_progress WHERE owner_id = ? AND request_key = ?
                """, Boolean.class, dialog.id(), kind, text, owner, requestKey);
            if (!Boolean.TRUE.equals(same)) {
                throw new ContractException(new ErrorInfo(ErrorCode.CONFLICT, "Ключ запроса уже использован.", false));
            }
        }
        return "Запись сохранена в #" + dialog.project() + " · " + LABELS.get(kind);
    }

    public record Note(String project, String kind, long entry, String description) {}

    /** One latest note per category, newest first. Resolve the project from the task, never from prompt text. */
    public List<Note> latest(ExecutionContext context) {
        return db.query("""
            SELECT * FROM (
                SELECT DISTINCT ON (p.kind) p.project_key, p.kind, p.entry_id, p.description
                FROM tasks t
                JOIN conversations c ON c.id = t.conversation_id AND c.owner_id = t.owner_id
                JOIN project_progress p ON p.owner_id = c.owner_id AND p.project_key = c.project_key
                WHERE t.id = ? AND t.owner_id = ? AND t.conversation_id = ? AND t.workspace_id = ?
                  AND c.deleted_at IS NULL AND c.project_key <> ''
                ORDER BY p.kind, p.entry_id DESC
            ) latest ORDER BY entry_id DESC
            """, (rs, row) -> new Note(rs.getString("project_key"), rs.getString("kind"),
                rs.getLong("entry_id"), rs.getString("description")),
            context.getTaskId(), context.getOwnerId(), context.getConversationId(), context.getWorkspaceId());
    }

    public String report(UUID owner, long number, int page) {
        if (page < 1) throw invalid("Укажите страницу от 1.");
        String project = dialog(owner, number).project();
        var rows = db.query("""
            SELECT to_char(created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD HH24:MI'), kind, description
            FROM project_progress WHERE owner_id = ? AND project_key = ?
            ORDER BY entry_id DESC LIMIT ? OFFSET ?
            """, (rs, row) -> rs.getString(1) + " · " + LABELS.get(rs.getString(2)) + " · " + rs.getString(3),
            owner, project, PAGE_SIZE + 1, (page - 1L) * PAGE_SIZE);
        String heading = "Прогресс #" + project + " · UTC";
        if (rows.isEmpty()) return heading + (page == 1 ? "\nЗаписей пока нет." : "\nНа этой странице нет записей.");
        String result = heading + "\n" + String.join("\n", rows.subList(0, Math.min(rows.size(), PAGE_SIZE)));
        return rows.size() > PAGE_SIZE ? result + "\nДальше → /progress " + (page + 1) : result;
    }

    private static ContractException invalid(String message) {
        return new ContractException(new ErrorInfo(ErrorCode.INVALID_ARGUMENT, message, false));
    }
}
