package com.aiassistant.project;

import com.aiassistant.budget.PlanRouting;
import com.fasterxml.jackson.databind.ObjectMapper;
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

    private final ObjectMapper json;

    ProjectProgress(ProjectService project, ProjectScheduler scheduler, JdbcTemplate db, ObjectMapper json) {
        this.json = json;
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
                    a.markdown IS NOT NULL AS ready, pos.plan_step,pos.part_index,pos.part_count,pos.repair_number,
                    latest.dev_correction, latest.dev_fix, req.round_no AS context_round,req.origin AS context_origin,
                    EXISTS(SELECT 1 FROM project_pending_coverage pc WHERE pc.task_id=q.task_id) AS pending_coverage,
                    CASE WHEN q.error_code IN ('PATCH_REJECTED','PATCH_UNSAFE')
                        THEN current_task.error->>'message' END AS patch_problem,
                    EXISTS(SELECT 1 FROM llm_budget_calls c WHERE c.task_id=q.task_id AND c.state='UNKNOWN') AS unknown_cost,
                    left(a.base_sha, 8) AS base, prior.target_criterion, job.rereview_of IS NOT NULL AS repeated,
                    (SELECT failed.error->>'code' FROM project_task_links retry JOIN tasks failed ON failed.id=retry.task_id
                        WHERE retry.rereview_of=q.task_id AND failed.status='FAILED'
                        ORDER BY failed.created_at DESC LIMIT 1) AS review_error
                FROM project_pipeline q JOIN github_projects p ON p.id=q.project_id
                LEFT JOIN project_development_positions pos ON pos.dev_review=q.feedback_id AND pos.turn=q.dev_turn
                LEFT JOIN project_task_links latest ON latest.task_id=q.task_id
                LEFT JOIN project_context_requests req ON req.task_id=CASE WHEN q.stage='DEVELOPMENT_BLOCKED'
                    THEN q.task_id ELSE latest.dev_context_source END
                LEFT JOIN tasks current_task ON current_task.id=q.task_id
                LEFT JOIN tasks t ON t.id=q.analysis_id
                LEFT JOIN project_analyses a ON a.task_id=q.analysis_id
                LEFT JOIN project_task_links author ON author.task_id=q.analysis_id
                LEFT JOIN project_task_links job ON job.task_id=CASE
                    WHEN q.stage IN ('DEVELOPMENT','DEVELOPMENT_BLOCKED','REVIEW','CODE_REVIEWED','CODE_BLOCKED') THEN q.feedback_id ELSE q.task_id END
                LEFT JOIN project_plan_reviews prior ON prior.task_id=CASE
                    WHEN q.stage='PLAN_REVISION' THEN q.feedback_id ELSE author.revision_of END
                WHERE p.owner_id=? AND lower(p.repository)=lower(?) AND (?::int IS NULL OR q.number=?)
                ORDER BY CASE q.status WHEN 'RUNNING' THEN 0 WHEN 'QUEUED' THEN 1 ELSE 2 END,
                    (q.decision='APPROVED' AND q.issue_state='open') DESC, q.number LIMIT 13
                """, (rs, i) -> render(rs, detail, time), detail, owner, status.repository(), number, number);
        if (detail && rows.isEmpty()) return "Задача не найдена. Проверьте /backlog.";
        var out = new StringBuilder("Планировщик · ").append(status.repository()).append("\n")
                .append(scheduler.summary(status,time));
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

    String codeReview(UUID owner, int number) {
        var repo = project.check(owner);
        var rows = db.query("""
                SELECT l.code_round,l.code_part,r.part_count,r.verdict,r.report::text,r.reviewer_model,
                       left(r.commit_sha,10) AS tip,left(r.base_sha,10) AS base,array_to_string(r.missing,', ') AS missing,
                       q.stage,q.status,q.error_code,q.code_part AS current_part
                FROM project_pipeline q JOIN github_projects p ON p.id=q.project_id
                JOIN project_task_links l ON l.dev_review=q.feedback_id AND l.stage='REVIEW'
                JOIN project_code_reviews r ON r.task_id=l.task_id
                JOIN tasks t ON t.id=l.task_id AND t.status='SUCCEEDED'
                WHERE p.owner_id=? AND lower(p.repository)=lower(?) AND q.number=? AND q.decision='APPROVED'
                ORDER BY l.code_round DESC,l.code_part DESC
                """, (rs,i) -> {
            var out = new StringBuilder();
            if (i==0) {
                out.append("Ревью кода №").append(number).append(" · ").append(PlanRouting.display(rs.getString("reviewer_model")));
                if ("REVIEW".equals(rs.getString("stage")) && "FAILED".equals(rs.getString("status"))) {
                    out.append("\nПроверка остановлена · ").append(rs.getString("error_code"));
                }
                out.append("\nСохранённые результаты · от новых к старым\n");
            }
            int round=rs.getInt("code_round");
            out.append("\nПроход ").append(round+1).append(" · ").append(rs.getString("base"))
                    .append(" → ").append(rs.getString("tip")).append(" · часть ").append(rs.getInt("code_part"))
                    .append("/").append(rs.getInt("part_count")).append("\n").append(switch (rs.getString("verdict")) {
                        case "APPROVED" -> "Код одобрен · слияния нет";
                        case "CHANGES" -> round<2 ? "Возврат Sol на доработку" : "Лимит доработок исчерпан · нужен владелец";
                        case "MORE" -> "Промежуточный отчёт";
                        default -> "Нужен разбор владельца";
                    }).append("\n");
            if (!rs.getString("missing").isEmpty() && !"MORE".equals(rs.getString("verdict")))
                out.append("Без подтверждения · критерии ").append(rs.getString("missing")).append("\n");
            var report=AnalysisDocument.decode(json,rs.getString("report"));
            if (report.hasNonNull("limitation")) out.append("Ограничение · ").append(report.path("limitation").asText()).append("\n");
            report.path("findings").forEach(f -> out.append(CodeReview.finding(f)).append("\n"));
            report.path("evidence").forEach(e -> out.append("К").append(e.path("n").asInt()).append(" · ")
                    .append(e.path("path").asText()).append(":").append(e.path("line").asInt())
                    .append(" · ").append(e.path("reason").asText()).append("\n"));
            return out.toString();
        },owner,repo,number);
        return rows.isEmpty() ? "Ревью кода пока нет. Состояние задачи · /progress " + number : String.join("",rows);
    }

    String changes(UUID owner, int number) {
        var repo = project.check(owner);
        var rows = db.query("""
                SELECT l.code_round,l.dev_turn,l.dev_review,l.number,l.revision,l.decision_version,l.dev_fix,s.summary,s.checks,
                       CASE WHEN req.task_id IS NOT NULL THEN 'CONTEXT'
                            WHEN s.intermediate_passed IS FALSE AND s.outcome='STEP' THEN 'REPAIR' ELSE s.outcome END AS outcome,
                       req.round_no,req.paths::text AS requested_files,req.origin,req.reading->>'edit' AS next_edit,
                       s.context_info->>'bytes' AS prompt_bytes,s.context_info->>'tokens' AS prompt_tokens,
                       s.context_info->>'maxBytes' AS max_bytes,
                       (SELECT string_agg(path,', ' ORDER BY path)
                        FROM jsonb_array_elements_text(s.context_info->'pinned') AS names(path)) AS pinned,
                       jsonb_array_length(s.context_info->'visible') AS visible,s.context_info->>'available' AS available,
                       s.context_info->>'round' AS context_round,
                       s.context_info->>'focus' AS focus_file,
                       (SELECT string_agg(path,', ' ORDER BY path)
                        FROM jsonb_array_elements_text(s.context_info->'visible') AS names(path)
                        WHERE jsonb_exists(s.context_info->'requested',path)
                           OR jsonb_exists(s.context_info->'pinned',path)
                           OR path=s.context_info->>'focus') AS complete_files,
                       diagnosis.info->>'strategy' AS strategy,diagnosis.info->>'excessBytes' AS excess_bytes,
                       diagnosis.info->>'excessTokens' AS excess_tokens,
                       diagnosis.info->>'originalBytes' AS original_bytes,
                       (SELECT string_agg(key||' · '||value,', ' ORDER BY key)
                        FROM jsonb_each_text(diagnosis.info->'fileBytes')) AS source_sizes,
                       (SELECT string_agg(key||' ['||(value->>'start')||'…'||(value->>'end')||'/'||
                               (value->>'total')||']',', ' ORDER BY key)
                        FROM jsonb_each(diagnosis.info->'slices')) AS slices,
                       left(s.commit_sha,12) AS sha, s.files::text AS files, l.dev_correction,
                       pos.plan_step,pos.part_index,pos.part_count,pos.repair_number,prior.previous_outcome
                FROM project_pipeline q JOIN github_projects p ON p.id=q.project_id
                JOIN project_task_links l ON l.dev_review=q.feedback_id
                JOIN project_development_steps s ON s.task_id=l.task_id
                LEFT JOIN project_final_rechecks prior ON prior.task_id=s.task_id
                LEFT JOIN project_context_requests req ON req.task_id=s.task_id
                CROSS JOIN LATERAL (SELECT coalesce(nullif(s.context_info->'refused','null'::jsonb),
                    s.context_info->'pressure') AS info) diagnosis
                LEFT JOIN project_development_positions pos ON pos.dev_review=l.dev_review AND pos.turn=l.dev_turn
                WHERE p.owner_id=? AND lower(p.repository)=lower(?) AND q.number=? AND q.decision='APPROVED'
                ORDER BY l.code_round DESC,l.dev_turn DESC,l.dev_fix DESC,s.created_at DESC
                """, (rs, i) -> {
            var out = new StringBuilder();
            if (i == 0) {
                out.append("Задача №").append(number).append(" · локальная ветка ")
                        .append("agent/issue-").append(number).append("-r").append(rs.getInt("revision"))
                        .append("-d").append(rs.getLong("decision_version")).append("\n")
                        .append("project-work/").append(rs.getString("dev_review")).append(".git")
                        .append("\nПубликации и слияния нет. Локальная проверка не заменяет CI.\n");
            }
            out.append("\n").append(DevelopmentPlan.label(rs)).append(" · ").append(rs.getString("sha"))
                    .append(" · ").append(rs.getString("outcome"));
            if (rs.getInt("code_round")>0) out.append(" · после ревью ").append(rs.getInt("code_round")).append("/2");
            if (rs.getString("previous_outcome")!=null) out.append(" · повторная проверка покрытия");
            if (rs.getInt("dev_fix")>0) out.append(" · исправление кода ").append(rs.getInt("dev_fix")).append("/2");
            if (rs.getInt("dev_correction")>0) out.append(" · исправление ответа ").append(rs.getInt("dev_correction")).append("/2");
            if (rs.getString("prompt_bytes")!=null) {
                out.append("\nКонтекст · файлов ").append(rs.getInt("visible")).append("/").append(rs.getInt("available"))
                        .append(" · ≈").append(rs.getInt("prompt_tokens")).append(" токенов · ").append(rs.getInt("prompt_bytes"));
                if (rs.getInt("max_bytes")>0) out.append("/").append(rs.getInt("max_bytes"));
                out.append(" байт");
                if (rs.getInt("context_round")>0) out.append(" · дополнение ").append(rs.getInt("context_round")).append("/2");
                if (i==0 && rs.getString("pinned")!=null) out.append("\nЗакреплены по диагностике · ").append(clean(rs.getString("pinned"),500));
                if (i==0 && rs.getString("focus_file")!=null) out.append("\nПриоритет · ").append(clean(rs.getString("focus_file"),166));
                if (i==0 && rs.getString("complete_files")!=null)
                    out.append("\nЦеликом для правки · ").append(clean(rs.getString("complete_files"),650));
                if (rs.getString("source_sizes")!=null && i==0) out.append("\nРазмеры файлов в байтах · ")
                        .append(clean(rs.getString("source_sizes"),650));
                if (rs.getInt("excess_bytes")>0 || rs.getInt("excess_tokens")>0) {
                    out.append("\nДо сокращения · ").append(rs.getInt("original_bytes")).append(" байт")
                            .append(" · превышение на ").append(rs.getInt("excess_bytes")).append(" байт и ")
                            .append(rs.getInt("excess_tokens")).append(" токенов · ").append(switch(rs.getString("strategy")){
                                case "COMPACT" -> "план сокращён";
                                case "SLICES" -> "чтение по частям";
                                default -> "не помещается";
                            });
                }
                if (rs.getString("slices")!=null) out.append("\nТолько чтение · ").append(clean(rs.getString("slices"),500));
                if (i==0 && rs.getString("origin")==null
                        && "BLOCKED".equals(rs.getString("outcome")) && "[]".equals(rs.getString("files")))
                    out.append("\nВернуть фрагмент или пропущенный файл целиком · /refocus ").append(number).append(" путь");
            }
            if (rs.getString("origin")!=null) {
                if (rs.getString("next_edit")!=null)
                    out.append("\nЦель следующего запроса · ").append(clean(rs.getString("next_edit"),166));
                return out.append("\nЗапрос файлов ").append(rs.getInt("round_no")).append("/2")
                        .append(" · ").append(switch(rs.getString("origin")) {
                            case "OWNER" -> "владелец";
                            case "RECOVERY" -> "автовосстановление 1/1";
                            default -> "модель";
                        }).append(" · ").append(clean(rs.getString("requested_files"),500)).append("\n").toString();
            }
            out.append("\n").append(clean(rs.getString("summary"),320))
                    .append("\n").append(clean(rs.getString("files"),500)).append("\n")
                    .append(clean(rs.getString("checks"), i == 0 ? 1400 : 240)).append("\n");
            return out.toString();
        },owner,repo,number);
        return rows.isEmpty() ? "Сохранённых шагов разработки пока нет · /progress " + number
                : shorten(String.join("",rows),3900);
    }

    private String render(ResultSet rs, boolean detail, DateTimeFormatter time) throws SQLException {
        var text = new StringBuilder("№").append(rs.getInt("number"));
        if (detail) text.append(" · ").append(clean(rs.getString("title"), 140))
                .append(" · ред. ").append(rs.getInt("revision")).append("\n");
        else text.append(" · ");
        text.append(state(rs, time));
        if (rs.getInt("dev_turn") > 0) text.append(" · /changes ").append(rs.getInt("number"));
        if (detail && rs.getInt("dev_turn")>0) text.append(" · /codereview ").append(rs.getInt("number"))
                .append(" · /pr ").append(rs.getInt("number"));
        int round = rs.getInt("rework_round");
        if (round == 3) text.append(" · адресная доработка К").append(rs.getInt("target_criterion"));
        else if (round > 0) text.append(" · цикл ").append(round).append(" из 2");
        if (rs.getBoolean("repeated") && !"PLAN_REVIEW".equals(rs.getString("stage"))) {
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
        if ("FAILED".equals(rs.getString("status"))) {
            if ("DEVELOPMENT".equals(stage)) {
                String code=rs.getString("error_code");
                String reason=switch (code) {
                    case "TIMEOUT", "DEADLINE_EXCEEDED" -> "истекло время ожидания";
                    case "LLM_UNAVAILABLE" -> "сбой связи со шлюзом или провайдером";
                    case "LLM_REJECTED" -> "запрос отклонён";
                    case "OUTPUT_LIMIT" -> "превышен лимит ответа";
                    case "PATCH_UNSAFE" -> "защитная остановка · " + rs.getString("patch_problem");
                    case "PATCH_REJECTED" -> rs.getString("patch_problem")
                            + (rs.getInt("dev_correction")>=2 ? " · исчерпаны 2 исправления" : "");
                    default -> "ошибка разработки";
                };
                return "разработка · " + DevelopmentPlan.label(rs) + " · последняя попытка · " + reason + " (" + code + ")"
                        + (rs.getBoolean("unknown_cost") ? "\nРасход не подтверждён, резерв сохранён · /budget" : "");
            }
            return "ошибка · " + rs.getString("error_code") + " · автоматический повтор остановлен";
        }
        String work = switch (stage) {
            case "PLAN_REVIEW" -> rs.getBoolean("repeated") ? "повторное ревью плана" : "ревью плана";
            case "PLAN_REVISION" -> "доработка плана";
            case "REVIEW" -> "ревью кода Astra · проход " + (rs.getInt("code_round")+1) + " · часть " + rs.getInt("code_part");
            case "DEVELOPMENT" -> "разработка · " + DevelopmentPlan.label(rs)
                    + (rs.getInt("code_round")>0 ? " · после ревью " + rs.getInt("code_round") + "/2" : "")
                    + (rs.getInt("context_round")>0 ? " · дополнение контекста " + rs.getInt("context_round") + "/2" : "")
                    + (rs.getInt("dev_fix")>0 ? " · исправление кода " + rs.getInt("dev_fix") + "/2" : "")
                    + (rs.getInt("dev_correction")>0 ? " · исправление ответа " + rs.getInt("dev_correction") + "/2" : "");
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
            case "DEVELOPMENT" -> rs.getInt("code_round")>0 ? "доработка после ревью кода " + rs.getInt("code_round") + "/2"
                    + (scheduler.codeReviewEnabled() ? "" : " · выключена")
                    : "разбор готов · ревью пройдено · " + (!scheduler.developmentEnabled()
                    ? "локальная разработка выключена"
                    : ("REPAIR".equals(rs.getString("dev_outcome")) ? "ожидает исправления" : "ожидает разработки")
                    + " · " + DevelopmentPlan.label(rs));
            case "DEVELOPMENT_BLOCKED" -> rs.getString("context_origin")==null
                    ? "разработка остановлена · нужен разбор владельца"
                    : switch (rs.getString("context_origin")) {
                        case "RECOVERY" -> "ожидает автовосстановления 1/1";
                        case "OWNER" -> "ожидает продолжения по выбору владельца";
                        default -> "ожидает дополнения контекста " + rs.getInt("context_round") + "/2";
                    } + " · " + DevelopmentPlan.label(rs);
            case "REVIEW" -> rs.getBoolean("pending_coverage") ? "ожидает повторной проверки покрытия"
                    : !scheduler.codeReviewEnabled() ? "локальные проверки пройдены · ожидает ревью кода · авторевью выключено"
                    : "ожидает ревью кода Astra · проход " + (rs.getInt("code_round")+1) + " · часть " + rs.getInt("code_part");
            case "CODE_REVIEWED" -> "код одобрен Astra · публикация и слияние в /pr " + rs.getInt("number");
            case "CODE_BLOCKED" -> "ревью кода · нужен разбор владельца";
            case "DELIVERY" -> "ожидает подтверждения слияния";
            default -> "ожидает проверки";
        };
    }
}
