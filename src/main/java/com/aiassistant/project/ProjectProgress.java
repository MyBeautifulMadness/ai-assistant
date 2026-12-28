package com.aiassistant.project;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

import static com.aiassistant.project.ProjectCommands.clean;
import static com.aiassistant.project.ProjectCommands.shorten;

@Component
class ProjectProgress {
    private final ProjectService project;
    private final ProjectScheduler scheduler;
    private final JdbcTemplate db;

    ProjectProgress(ProjectService project, ProjectScheduler scheduler, JdbcTemplate db) {
        this.project = project;
        this.scheduler = scheduler;
        this.db = db;
    }

    String show(UUID owner, Integer number, DateTimeFormatter time) {
        var status = project.status(owner);
        boolean detail = number != null;
        var rows = db.query("""
                SELECT q.*, cardinality(q.blockers) AS pending, array_to_string(q.blockers[1:6], ', №') AS unmet,
                    CASE WHEN ? AND t.status='SUCCEEDED' THEN t.answer END AS analysis,
                    a.markdown IS NOT NULL AS ready,
                    left(a.base_sha, 8) AS base, prior.target_criterion, job.rereview_of IS NOT NULL AS repeated,
                    (SELECT failed.error->>'code' FROM project_task_links retry JOIN tasks failed ON failed.id=retry.task_id
                        WHERE retry.rereview_of=q.task_id AND failed.status='FAILED'
                        ORDER BY failed.created_at DESC LIMIT 1) AS review_error
                FROM project_pipeline q JOIN github_projects p ON p.id=q.project_id
                LEFT JOIN tasks t ON t.id=q.analysis_id
                LEFT JOIN project_analyses a ON a.task_id=q.analysis_id
                LEFT JOIN project_task_links author ON author.task_id=q.analysis_id
                LEFT JOIN project_task_links job ON job.task_id=q.task_id
                LEFT JOIN project_plan_reviews prior ON prior.task_id=CASE
                    WHEN q.stage='PLAN_REVISION' THEN q.feedback_id ELSE author.revision_of END
                WHERE p.owner_id=? AND lower(p.repository)=lower(?) AND (?::int IS NULL OR q.number=?)
                ORDER BY CASE q.status WHEN 'RUNNING' THEN 0 WHEN 'QUEUED' THEN 1 ELSE 2 END,
                    (q.decision='APPROVED' AND q.issue_state='open') DESC, q.number LIMIT 13
                """, (rs, i) -> render(rs, detail, time), detail, owner, status.repository(), number, number);
        if (detail && rows.isEmpty()) return "Задача не найдена. Проверьте /backlog.";
        var out = new StringBuilder("Планировщик · ").append(status.repository()).append("\n")
                .append(scheduler.summary(status));
        rows.stream().limit(12).forEach(row -> out.append("\n").append(row));
        if (rows.size() > 12) out.append("\nПоказаны первые 12. Остальные — /backlog.");
        if (!detail) out.append("\n\n/progress 1 — подробности · /issue 1 — требования");
        if (detail) {
            var files = project.artifacts(owner, number);
            if (files != null) {
                out.append("\n").append(files.estimate().lines().skip(1).findFirst().orElse(""))
                        .append("\n/estimate ").append(number).append(" · /review ").append(number);
            }
        }
        return shorten(out.toString(), 3900);
    }

    private String render(ResultSet rs, boolean detail, DateTimeFormatter time) throws SQLException {
        var text = new StringBuilder("№").append(rs.getInt("number"));
        if (detail) text.append(" · ").append(clean(rs.getString("title"), 140))
                .append(" · ред. ").append(rs.getInt("revision")).append("\n");
        else text.append(" · ");
        text.append(state(rs, time));
        int round = rs.getInt("rework_round");
        if (round == 3) text.append(" · адресная доработка К").append(rs.getInt("target_criterion"));
        else if (round > 0) text.append(" · цикл ").append(round).append(" из 2");
        if (rs.getBoolean("repeated") && "SUCCEEDED".equals(rs.getString("status"))) {
            text.append(" · повторное ревью");
        }
        if (detail && PlanReview.canRepeat(rs.getString("stage"))) {
            if (rs.getString("review_error") != null) {
                text.append("\nОшибка повторного ревью · ").append(rs.getString("review_error"))
                        .append(" · сохранён предыдущий вердикт");
            }
            text.append("\nПроверить тот же план ещё раз · /rereview ").append(rs.getInt("number"));
        }
        if (detail && round == 2 && ("OWNER_DECISION".equals(rs.getString("stage"))
                || "MANUAL".equals(rs.getString("stage")))) {
            text.append("\nОдна адресная правка с подтверждением · /revise ").append(rs.getInt("number"))
                    .append(" номер_критерия");
        }
        var blockers = rs.getString("unmet");
        if (!blockers.isEmpty() && "open".equals(rs.getString("issue_state"))) {
            text.append(" · ждёт №").append(blockers);
            if (rs.getInt("pending") > 6) text.append("…");
            if (detail) text.append("\nДля зависимостей нужно подтверждение результата и закрытие с выполнением.");
        }
        var answer = rs.getString("analysis");
        if (answer != null) {
            text.append("\n\nАналитика");
            if (rs.getString("base") != null) text.append(" · коммит ").append(rs.getString("base"));
            text.append("\n")
                    .append(answer.replaceAll("[\\p{Cf}\\p{Cc}&&[^\\n]]", ""));
            if (rs.getBoolean("ready")) {
                text.append("\n/analysis ").append(rs.getInt("number")).append(" · /diagram ").append(rs.getInt("number"));
            }
        }
        return text.toString();
    }

    private String state(ResultSet rs, DateTimeFormatter time) throws SQLException {
        String stage = rs.getString("stage");
        if ("CLOSED".equals(stage)) return "закрыта без подтверждения результата";
        if ("DONE".equals(stage)) return "выполнение подтверждено";
        if ("BACKLOG".equals(stage)) return "REJECTED".equals(rs.getString("decision")) ? "отклонена" : "на рассмотрении";
        if ("FAILED".equals(rs.getString("status"))) return "ошибка · " + rs.getString("error_code")
                + " · автоматический повтор остановлен";
        String work = switch (stage) {
            case "PLAN_REVIEW" -> rs.getBoolean("repeated") ? "повторное ревью плана" : "ревью плана";
            case "PLAN_REVISION" -> "доработка плана";
            default -> "анализ";
        };
        if ("QUEUED".equals(rs.getString("status"))) {
            var retry = rs.getTimestamp("resume_at");
            return retry == null ? work + " в очереди" : work + " · пауза · " + rs.getString("pause_reason")
                    + " · проверка с " + time.format(retry.toInstant());
        }
        if ("RUNNING".equals(rs.getString("status"))) return "идёт " + work;
        if (rs.getInt("criteria") == 0) return "нет критериев готовности";
        if (rs.getInt("input_bytes") > 24000) return "карточка слишком велика для анализа";
        return switch (stage) {
            case "ANALYSIS" -> rs.getInt("analysis_round") > 0 ? "ответы получены · ожидает продолжения" : "одобрена для анализа";
            case "QUESTIONS" -> "ждёт ответа владельца · /questions " + rs.getInt("number");
            case "INCOMPLETE" -> "нужно уточнить требования в GitHub и одобрить новую редакцию";
            case "UNREVIEWED" -> "архивный разбор без ревью · новое одобрение нужно для повторного анализа";
            case "PLAN_REVIEW" -> "план готов · ожидает независимого ревью";
            case "CHANGES_REQUIRED" -> "нужна доработка плана · /review " + rs.getInt("number")
                    + " · разрешить до 4 вызовов — /revise " + rs.getInt("number");
            case "PLAN_REVISION" -> "замечания получены · ожидает доработки";
            case "OWNER_DECISION" -> "остались замечания · нужно решение владельца · /questions " + rs.getInt("number");
            case "MANUAL" -> "решение записано · автоматические попытки закончились";
            case "DEVELOPMENT" -> "разбор готов · ревью пройдено · исполнитель разработки пока не подключён";
            case "REVIEW" -> "ожидает ревью";
            case "DELIVERY" -> "ожидает подтверждения слияния";
            default -> "ожидает проверки";
        };
    }
}
