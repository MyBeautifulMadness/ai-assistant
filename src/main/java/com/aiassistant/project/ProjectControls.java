package com.aiassistant.project;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/** Serialize owner decisions and GitHub snapshot publication on the same project row. */
@Component
class ProjectControls {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final SecureRandom random = new SecureRandom();

    ProjectControls(JdbcTemplate db, PlatformTransactionManager transactions) {
        this.db = db;
        tx = new TransactionTemplate(transactions);
    }

    record Request(UUID owner, String repository, Long update) {
        String channel() { return update == null ? "CLI" : "TELEGRAM"; }
    }
    private record Project(UUID id, boolean paused, boolean syncing, boolean synced) {}
    record Item(int number, int revision, String decision, long version, String title, String state) {
        String signature() { return number + ":" + revision + ":" + decision + ":" + version; }
    }
    record Result(List<Item> items, Integer code, int changed, String problem) {
        static Result problem(String text) { return new Result(List.of(), null, 0, text); }
    }

    private Project lock(Request request) {
        db.update("INSERT INTO github_projects(owner_id,repository) VALUES (?,?) ON CONFLICT DO NOTHING",
                request.owner(), request.repository());
        return db.queryForObject("""
                SELECT id, paused, coalesce(lease_until>now(),false),
                    last_success_at IS NOT NULL AND last_error IS NULL AND sync_token IS NULL
                FROM github_projects WHERE owner_id=? AND lower(repository)=lower(?) FOR UPDATE
                """, (rs, i) -> new Project(rs.getObject(1, UUID.class), rs.getBoolean(2), rs.getBoolean(3),
                rs.getBoolean(4)), request.owner(), request.repository());
    }

    private boolean recordAction(UUID project, Request request, String action, String selection) {
        return db.update("""
                INSERT INTO project_actions(project_id, channel, telegram_update, action, selection)
                VALUES (?,?,?,?,?) ON CONFLICT (project_id, telegram_update) DO NOTHING
                """, project, request.channel(), request.update(), action, selection) == 1;
    }

    String revise(Request request, int number) {
        return tx.execute(status -> {
            var project = lock(request);
            if (!project.synced()) return "Дождитесь успешной синхронизации · /project.";
            if (!recordAction(project.id(), request, "REVISE", String.valueOf(number))) {
                return "Это сообщение уже обработано. Проверьте /progress " + number + ".";
            }
            int changed = db.update("""
                    UPDATE project_plan_reviews r SET allow_revision=true FROM project_pipeline q
                    WHERE q.project_id=? AND q.number=? AND q.stage='CHANGES_REQUIRED'
                      AND r.task_id=q.task_id AND NOT r.passed AND NOT r.allow_revision AND q.rework_round=0
                    """, project.id(), number);
            return changed == 1 ? "Доработка разрешена для задачи №" + number + ". До двух циклов · /progress " + number
                    : "Нет прежнего плана, ожидающего разрешения на доработку. Проверьте /progress " + number + ".";
        });
    }

    String pause(Request request, boolean pause) {
        return tx.execute(status -> {
            var project = lock(request);
            if (!recordAction(project.id(), request, pause ? "PAUSE" : "RESUME", null)) {
                return "Это сообщение уже обработано. Текущее состояние — /project.";
            }
            if (pause == project.paused()) {
                return pause ? "Проект уже на паузе." : "Пауза проекта уже снята.";
            }
            db.update("UPDATE github_projects SET paused=? WHERE id=?", pause, project.id());
            return pause ? "Проект на паузе. Новые шаги не начнутся. Текущий шаг может завершиться. "
                    + "Личные поручения и синхронизация доступны. Снять паузу — /resume."
                    : "Пауза снята. Прежние решения сохранены. Проверить состояние — /project.";
        });
    }

    Result decide(Request request, String action, int first, int last, Integer code) {
        return tx.execute(status -> {
            var project = lock(request);
            if (project.syncing()) return Result.problem("Идёт синхронизация. Повторите команду после неё — /project.");
            if (action.equals("APPROVED") && !project.synced()) {
                return Result.problem("Сначала обновите проект через /sync и проверьте /project.");
            }
            var items = db.query("""
                    SELECT i.number, i.revision, v.decision, v.decision_version, v.content->>'title', v.content->>'state'
                    FROM project_issues i JOIN project_issue_versions v USING(project_id,number,revision)
                    WHERE project_id=? AND i.present AND i.number BETWEEN ? AND ? ORDER BY i.number
                    """, (rs, i) -> new Item(rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getLong(4),
                    rs.getString(5), rs.getString(6)), project.id(), first, last);
            if (items.size() != last - first + 1) {
                return Result.problem("В списке есть отсутствующая задача. Ничего не изменено. Проверьте /backlog.");
            }
            for (var item : items) {
                if (!item.state().equals("open")) {
                    return Result.problem("Задача №" + item.number() + " закрыта. Ничего не изменено.");
                }
            }
            String signature = items.stream().map(Item::signature).collect(Collectors.joining(","));
            if (code == null) {
                if (items.stream().allMatch(item -> action.equals(item.decision()))) {
                    return Result.problem("Для всех выбранных задач это решение уже принято.");
                }
                int challenge = random.nextInt(100000, 1000000);
                db.update("""
                        INSERT INTO project_previews(project_id,channel,action,selection,code,expires_at)
                        VALUES (?,?,?,?,?,now()+interval '10 minutes')
                        ON CONFLICT (project_id,channel) DO UPDATE SET action=excluded.action, selection=excluded.selection,
                            code=excluded.code, expires_at=excluded.expires_at
                        """, project.id(), request.channel(), action, signature, challenge);
                return new Result(items, challenge, 0, null);
            }
            int consumed = db.update("""
                    DELETE FROM project_previews WHERE project_id=? AND channel=? AND action=? AND code=?
                        AND selection=? AND expires_at>clock_timestamp()
                    """, project.id(), request.channel(), action, code, signature);
            if (consumed == 0) {
                return Result.problem("Код недействителен или карточки изменились. Ничего не изменено. "
                        + "Повторите команду без кода и сверьте редакции.");
            }
            if (!recordAction(project.id(), request, action, signature)) {
                return Result.problem("Это сообщение уже обработано. Проверьте /backlog.");
            }
            int changed = db.update("""
                    UPDATE project_issue_versions v SET decision=?, decision_version=decision_version+1
                    FROM project_issues i WHERE i.project_id=v.project_id AND i.number=v.number AND i.revision=v.revision
                        AND i.project_id=? AND i.present AND i.number BETWEEN ? AND ? AND v.decision<>?
                    """, action, project.id(), first, last, action);
            return new Result(items, null, changed, null);
        });
    }
}
