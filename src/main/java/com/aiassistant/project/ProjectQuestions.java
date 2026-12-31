package com.aiassistant.project;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class ProjectQuestions {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final ProjectWindow window;
    private final ZoneId zone;
    private final LocalTime from;
    private final LocalTime until;
    private final boolean notify;

    ProjectQuestions(JdbcTemplate db, ObjectMapper json, PlatformTransactionManager transactions, ProjectWindow window,
            @Value("${assistant.budget.zone}") String zone,
            @Value("${assistant.project.questions-from:18:00}") String from,
            @Value("${assistant.project.questions-until:22:00}") String until,
            @Value("${assistant.project.notify-questions:true}") boolean notify) {
        this.db = db;
        this.json = json;
        this.tx = new TransactionTemplate(transactions);
        this.window = window;
        this.zone = ZoneId.of(zone);
        this.from = LocalTime.parse(from);
        this.until = LocalTime.parse(until);
        this.notify = notify;
    }

    private record Item(long id, int number, int revision, String question, List<String> options, boolean escalation) {}
    public record Notice(UUID token, String text) {}

    private Item item(ResultSet rs, int index) throws SQLException {
        var variants = new ArrayList<String>();
        try {
            json.readTree(rs.getString("options")).forEach(option -> variants.add(option.asText()));
        } catch (JsonProcessingException e) {
            throw new SQLException("Malformed project question", e);
        }
        return new Item(rs.getLong("id"), rs.getInt("number"), rs.getInt("revision"),
                rs.getString("question"), variants, "OWNER_DECISION".equals(rs.getString("question_stage")));
    }

    String list(ProjectControls.Request request, Integer number) {
        var items = db.query("""
                SELECT * FROM project_open_questions WHERE owner_id=? AND lower(repository)=lower(?)
                    AND (?::int IS NULL OR number=?) ORDER BY id LIMIT 4
                """, this::item, request.owner(), request.repository(), number, number);
        var hours = notify && !from.equals(until) ? "Окно уведомлений · " + from + "–" + until + " · " + zone
                : "Уведомления о вопросах выключены.";
        return hours + "\n" + (items.isEmpty() ? "Открытых вопросов нет." : format(items));
    }

    private String format(List<Item> items) {
        var text = new StringBuilder("Нужны решения по проекту");
        for (var item : items.stream().limit(3).toList()) {
            text.append("\n\nЗадача №").append(item.number()).append(" · ред. ").append(item.revision())
                    .append(" · вопрос №").append(item.id()).append("\n").append(item.question());
            for (int i = 0; i < item.options().size(); i++) {
                text.append("\n").append(i + 1).append(") ").append(item.options().get(i));
            }
            text.append("\n/answer ").append(item.id()).append(" 1");
        }
        text.append("\n\nЗамените 1 на номер варианта или свой ответ. Решение попадёт в анализ проекта.");
        if (items.size() > 3) text.append("\nЕсть ещё вопросы. Откройте /questions номер_задачи.");
        return text.toString();
    }

    String answer(ProjectControls.Request request, String args) {
        var parts = args.strip().split("\\s+", 2);
        if (parts.length != 2 || !parts[0].matches("[1-9][0-9]{0,17}") || parts[1].length() > 800) {
            return "Отправьте /answer номер_вопроса ответ. Лимит ответа — 800 символов.";
        }
        String choice = ProjectCommands.clean(parts[1], 800);
        if (choice.isBlank()) return "Укажите ответ после номера вопроса.";
        long id = Long.parseLong(parts[0]);
        return tx.execute(status -> {
            // Serialize with publication of a new Issue revision and revocation of the current approval.
            db.queryForList("""
                    SELECT id FROM github_projects WHERE owner_id=? AND lower(repository)=lower(?) FOR UPDATE
                    """, UUID.class, request.owner(), request.repository());
            var items = db.query("""
                    SELECT * FROM project_open_questions WHERE owner_id=? AND lower(repository)=lower(?) AND id=?
                      AND sync_token IS NULL AND last_error IS NULL AND last_success_at>=?
                    """, this::item, request.owner(), request.repository(), id, window.freshSince(Instant.now()));
            if (items.isEmpty()) return "Ответ не записан. Проверьте /questions и актуальность /project.";
            var item = items.getFirst();
            String value = choice;
            if (choice.matches("[0-9]")) {
                int n = Integer.parseInt(choice);
                if (n < 1 || n > item.options().size()) return "Проверьте номер варианта в /questions.";
                value = item.options().get(n - 1);
            }
            int changed = db.update("""
                    UPDATE project_questions SET answer=?, answered_at=now(), channel=?, telegram_update=?, notice_token=NULL
                    WHERE id=? AND answer IS NULL
                    """, value, request.channel(), request.update(), id);
            if (changed != 1) return "Этот вопрос уже закрыт.";
            if (item.escalation()) {
                return "Решение сохранено · задача №" + item.number()
                        + ". Автоматические попытки закончились. Для нового анализа нужно новое одобрение. "
                        + "Доступные правки · /review " + item.number();
            }
            int left = db.queryForObject("""
                    SELECT count(*) FROM project_questions WHERE task_id=(SELECT task_id FROM project_questions WHERE id=?)
                       AND answer IS NULL
                    """, Integer.class, id);
            return "Ответ сохранён · вопрос №" + id + " · задача №" + item.number()
                    + (left == 0 ? "\nВсе ответы получены. Планировщик проверит условия продолжения."
                    : "\nОсталось вопросов · " + left + " · /questions " + item.number());
        });
    }

    boolean inside(Instant now) {
        LocalTime time = now.atZone(zone).toLocalTime();
        return notify && (from.isBefore(until) ? !time.isBefore(from) && time.isBefore(until)
                : !from.equals(until) && (!time.isBefore(from) || time.isBefore(until)));
    }

    public Notice claim(UUID owner, Instant now) {
        if (!inside(now) || !window.enabled() || !owner.equals(window.owner())) return null;
        UUID token = UUID.randomUUID();
        var rows = db.query("""
                WITH pending AS (
                    SELECT task_id FROM project_open_questions
                    WHERE owner_id=? AND lower(repository)=lower(?) AND NOT paused AND sync_token IS NULL
                      AND last_error IS NULL AND last_success_at>=? AND cardinality(blockers)=0
                      AND notified_at IS NULL AND (retry_at IS NULL OR retry_at<=?)
                    ORDER BY id LIMIT 1
                )
                UPDATE project_questions x SET notice_token=?,retry_at=? FROM project_open_questions q
                WHERE x.id=q.id AND x.task_id=(SELECT task_id FROM pending)
                    AND x.notified_at IS NULL AND x.answer IS NULL AND (x.retry_at IS NULL OR x.retry_at<=?)
                RETURNING x.id, q.number, q.revision, x.question, x.options, q.question_stage
                """, this::item, owner, window.repository(), window.freshSince(now), Timestamp.from(now),
                token, Timestamp.from(now.plusSeconds(120)), Timestamp.from(now));
        rows.sort(java.util.Comparator.comparingLong(Item::id));
        if (!rows.isEmpty()) return new Notice(token,format(rows));
        if (!window.ideasEnabled()) return null;
        var ideas=db.query("""
                UPDATE project_ideas i SET notice_token=?,retry_at=?
                WHERE i.id=(
                    SELECT x.id FROM project_ideas x JOIN github_projects p ON p.id=x.project_id
                    WHERE p.owner_id=? AND lower(p.repository)=lower(?) AND NOT p.paused
                      AND p.sync_token IS NULL AND p.last_error IS NULL AND p.last_success_at>=?
                      AND x.state IN ('PENDING','DENIED','HOLD','LINKED') AND x.notified_at IS NULL
                      AND (x.retry_at IS NULL OR x.retry_at<=?)
                    ORDER BY x.id LIMIT 1 FOR UPDATE OF x SKIP LOCKED)
                RETURNING i.id,i.draft->>'title',i.draft->>'goal',i.state,i.issue_number
                """,(r,n)->new Notice(token,"Предложение для бэклога №"+r.getInt(1)+" · "+r.getString(2)
                +"\n"+switch (r.getString(4)) {
                    case "DENIED" -> "GitHub отклонил публикацию. Проверьте право записи Issues и лимиты.";
                    case "HOLD" -> "Нужна ручная сверка с GitHub. Автоматического повтора не будет.";
                    case "LINKED" -> "Опубликовано и одобрено · /issue "+r.getInt(5);
                    default -> r.getString(3)+"\nВ GitHub пока не опубликовано.";
                }+"\n/idea "+r.getInt(1)+" — подробности"),
                token,Timestamp.from(now.plusSeconds(120)),owner,window.repository(),window.freshSince(now),Timestamp.from(now));
        return ideas.isEmpty()?null:ideas.getFirst();
    }

    public void sent(Notice notice) {
        db.update("""
                UPDATE project_questions SET notified_at=now(),notice_token=NULL,retry_at=NULL
                WHERE notice_token=? AND answer IS NULL
                """, notice.token());
        db.update("""
                UPDATE project_ideas SET notified_at=now(),notice_token=NULL,retry_at=NULL
                WHERE notice_token=? AND state IN ('PENDING','DENIED','HOLD','LINKED')
                """,notice.token());
    }
}
