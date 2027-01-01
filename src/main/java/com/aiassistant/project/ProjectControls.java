package com.aiassistant.project;

import com.aiassistant.budget.PlanRouting;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.task.Channel;
import com.aiassistant.contracts.task.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/** Serialize owner decisions and GitHub snapshot publication on the same project row. */
@Component
class ProjectControls {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final SecureRandom random = new SecureRandom();
    private final ProjectWindow window;
    private final ObjectMapper json;
    private final TaskService tasks;
    private final ProjectDeveloper developer;

    ProjectControls(JdbcTemplate db, PlatformTransactionManager transactions, ProjectWindow window, ObjectMapper json,
                    TaskService tasks,ProjectDeveloper developer) {
        this.developer=developer;
        this.tasks = tasks;
        this.db = db;
        this.window = window;
        this.json = json;
        tx = new TransactionTemplate(transactions);
    }

    record Request(UUID owner, String repository, Long update) {
        String channel() { return update == null ? "CLI" : "TELEGRAM"; }
    }
    record Project(UUID id, boolean paused, boolean syncing, boolean synced) {}
    record Item(int number, int revision, String decision, long version, String title, String state) {
        String signature() { return number + ":" + revision + ":" + decision + ":" + version; }
    }
    record Result(List<Item> items, Integer code, int changed, String problem) {
        static Result problem(String text) { return new Result(List.of(), null, 0, text); }
    }

    Project lock(Request request) {
        db.update("INSERT INTO github_projects(owner_id,repository) VALUES (?,?) ON CONFLICT DO NOTHING",
                request.owner(), request.repository());
        return db.queryForObject("""
                SELECT id, paused, coalesce(lease_until>now(),false),
                    last_success_at IS NOT NULL AND last_error IS NULL AND sync_token IS NULL
                FROM github_projects WHERE owner_id=? AND lower(repository)=lower(?) FOR UPDATE
                """, (rs, i) -> new Project(rs.getObject(1, UUID.class), rs.getBoolean(2), rs.getBoolean(3),
                rs.getBoolean(4)), request.owner(), request.repository());
    }

    boolean recordAction(UUID project, Request request, String action, String selection) {
        return db.update("""
                INSERT INTO project_actions(project_id, channel, telegram_update, action, selection)
                VALUES (?,?,?,?,?) ON CONFLICT (project_id, telegram_update) DO NOTHING
                """, project, request.channel(), request.update(), action, selection) == 1;
    }

    int preview(UUID project, Request request, String action, String selection) {
        int challenge = random.nextInt(100000, 1000000);
        db.update("""
                INSERT INTO project_previews(project_id,channel,action,selection,code,expires_at)
                VALUES (?,?,?,?,?,now()+interval '10 minutes')
                ON CONFLICT (project_id,channel) DO UPDATE SET action=excluded.action, selection=excluded.selection,
                    code=excluded.code, expires_at=excluded.expires_at
                """, project, request.channel(), action, selection, challenge);
        return challenge;
    }

    boolean consume(UUID project, Request request, String action, String selection, int code) {
        return db.update("""
                DELETE FROM project_previews WHERE project_id=? AND channel=? AND action=? AND code=?
                    AND selection=? AND expires_at>clock_timestamp()
                """, project, request.channel(), action, code, selection) == 1;
    }

    private record Stopped(UUID task,UUID conversation,String commit) {}

    String refocus(Request request,int number,String path,Integer code) {
        if (!window.developmentEnabled()) return "Автономная разработка отключена · /project.";
        if (!DevelopmentPatch.writable(path)) return "Нужен точный путь к разрешённому файлу текущего коммита · /changes "+number;
        return tx.execute(status -> {
            var project=lock(request);
            if (project.paused()) return "Проект на паузе · /resume.";
            if (!project.synced()) return "Дождитесь успешной синхронизации · /project.";
            var rows=db.query("""
                    SELECT q.task_id,t.conversation_id,s.commit_sha
                    FROM project_pipeline q JOIN github_projects p ON p.id=q.project_id
                    JOIN project_development_steps s ON s.task_id=q.task_id
                    JOIN tasks t ON t.id=q.task_id
                    JOIN project_task_links l ON l.task_id=q.task_id
                    LEFT JOIN project_context_requests prior ON prior.task_id=l.dev_context_source
                    WHERE q.project_id=? AND q.number=? AND p.last_success_at>=?
                      AND q.stage='DEVELOPMENT_BLOCKED' AND q.status='SUCCEEDED' AND q.dev_outcome='BLOCKED'
                      AND q.decision='APPROVED' AND q.issue_state='open' AND cardinality(q.blockers)=0
                      AND s.files='[]'::jsonb AND s.commit_sha=q.dev_commit
                      AND NOT jsonb_exists(s.context_info->'visible',?)
                      AND coalesce(prior.round_no,0)=(s.context_info->>'round')::int
                      AND NOT EXISTS (SELECT 1 FROM project_context_requests WHERE task_id=q.task_id)
                      AND NOT EXISTS (SELECT 1 FROM project_task_links WHERE dev_retry_of=q.task_id)
                      AND (SELECT count(*)=1 AND bool_and(state='SETTLED' AND workload='BACKGROUND'
                           AND operation='CHAT' AND routing_reason IN ('DEVELOPMENT','DEVELOPMENT_BELOW_10_PERCENT'))
                           FROM llm_budget_calls WHERE task_id=q.task_id)
                    """,(rs,i) -> new Stopped(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3)),
                    project.id(),number,window.freshSince(Instant.now()),path);
            if (rows.size()!=1) return "Нет остановки для продолжения или файл уже передан целиком · /changes "+number;
            var step=rows.getFirst();
            ProjectDeveloper.Preview preview;
            try {
                preview=developer.preview(step.task(),request.owner(),step.conversation(),step.commit(),path);
            } catch (DevelopmentContext.Overflow ex) {
                return "Обязательные данные не помещаются. Повтор не запущен.";
            } catch (ContractException ex) {
                return "Не удалось подтвердить снимок или путь в текущем коммите. Проверьте /project и /changes "+number;
            }
            var report=preview.report();
            if (!report.visible().contains(path)) return "Файл не помещается целиком. Повтор не запущен.";
            String signature=number+":"+step.task()+":"+step.commit()+":"+path;
            if (code==null) {
                int challenge=preview(project.id(),request,"REFOCUS",signature);
                return "Задача №"+number+" · "+step.commit().substring(0,12)+" · целиком "+path
                        +"\nКонтекст · "+report.bytes()+" байт · ≈"+report.tokens()+" токенов"
                        +"\nЦеликом · "+String.join(", ",report.visible())
                        +"\nФрагментов · "+report.pressure().slices().size()+" · дополнение "+report.round()+"/2"
                        +"\nПродолжение потратит фоновую квоту. Подтвердите здесь в течение 10 минут"
                        +"\n/refocus "+number+" "+path+" "+challenge;
            }
            if (!consume(project.id(),request,"REFOCUS",signature,code))
                return "Код недействителен или снимок изменился. Повторите /refocus "+number+" "+path;
            if (!recordAction(project.id(),request,"REFOCUS",signature)) return "Это сообщение уже обработано.";
            var next=preview.request();
            db.update("""
                    INSERT INTO project_context_requests(task_id,round_no,paths,origin,reading)
                    VALUES (?,?,?::jsonb,'OWNER',?::jsonb)
                    """,step.task(),next.round(),json.valueToTree(next.paths()).toString(),json.valueToTree(next.reading()).toString());
            return "Для правки выбран "+path+". Планировщик продолжит ту же часть в пределах бюджета · /progress "+number;
        });
    }

    private record Verdict(UUID review, int revision, int version, String stage, String author, String base) {}

    String rereview(Request request, int number, Integer code) {
        if (!window.enabled()) return "Планировщик проекта отключён. Проверьте /project.";
        return tx.execute(status -> {
            var project = lock(request);
            if (project.paused()) return "Проект на паузе. Снять паузу — /resume.";
            if (!project.synced()) return "Дождитесь успешной синхронизации · /project.";
            var rows = db.query("""
                    SELECT q.task_id,q.revision,q.rework_round+1,q.stage,a.author_model,left(a.base_sha,8)
                    FROM project_pipeline q JOIN github_projects p ON p.id=q.project_id
                    JOIN project_plan_reviews r ON r.task_id=q.task_id
                    JOIN project_analyses a ON a.task_id=q.analysis_id
                    WHERE q.project_id=? AND q.number=? AND p.last_success_at>=?
                      AND NOT r.passed
                      AND q.decision='APPROVED' AND q.issue_state='open' AND cardinality(q.blockers)=0
                      AND a.author_model IS NOT NULL AND a.markdown IS NOT NULL
                    """, (rs, i) -> new Verdict(rs.getObject(1, UUID.class), rs.getInt(2), rs.getInt(3),
                    rs.getString(4), rs.getString(5), rs.getString(6)), project.id(), number, window.freshSince(Instant.now()));
            if (rows.isEmpty() || !PlanReview.canRepeat(rows.getFirst().stage())) {
                return "Повторное ревью доступно для актуального плана с замечаниями без активной работы. "
                    + "Проверьте /progress " + number + " и свежесть /project.";
            }
            var prior = rows.getFirst();
            String signature = number + ":" + prior.review() + ":" + prior.stage();
            if (code == null) {
                String reviewer = PlanRouting.planningRoute(PlanRouting.independentReviewer(prior.author()), false);
                int challenge = preview(project.id(), request, "REREVIEW", signature);
                return "Повторное ревью · " + request.repository() + " · №" + number + " · ред. " + prior.revision()
                        + " · версия плана " + prior.version() + " · коммит " + prior.base()
                        + "\nРецензент · " + PlanRouting.display(reviewer) + " · один вызов из личного бюджета."
                        + "\nПлан останется прежним. Новый вердикт определит этап задачи. Автоправок не будет."
                        + "\nПодтвердите в этом интерфейсе в течение 10 минут\n/rereview " + number + " " + challenge;
            }
            if (!consume(project.id(), request, "REREVIEW", signature, code)) {
                return "Код недействителен или решение изменилось. Повторите /rereview " + number + ".";
            }
            if (!recordAction(project.id(), request, "REREVIEW", signature)) return "Это сообщение уже обработано.";
            var job = tasks.submitProjectReview(request.owner(), project.id(), Channel.valueOf(request.channel()), number);
            int linked = db.update("""
                    INSERT INTO project_task_links(task_id,project_id,number,revision,stage,decision_version,
                                                   analysis_round,review_of,rework_round,rereview_of)
                    SELECT ?,project_id,number,revision,'PLAN_REVIEW',decision_version,
                           analysis_round,analysis_id,rework_round,task_id
                    FROM project_pipeline WHERE project_id=? AND number=? AND task_id=?
                    """, job.getId(), project.id(), number, prior.review());
            if (linked != 1) throw new IllegalStateException("Plan changed during confirmation");
            return "Повторное ревью поставлено в очередь · версия плана " + prior.version()
                    + ". Статус — /progress " + number + ", результат — /review " + number + ".";
        });
    }

    private record Target(UUID review, int revision, String stage, String report) {}

    String target(Request request, int number, int criterion, Integer code) {
        return tx.execute(status -> {
            var project = lock(request);
            if (!project.synced()) return "Дождитесь успешной синхронизации · /project.";
            var rows = db.query("""
                    SELECT r.task_id,q.revision,q.stage,r.report::text
                    FROM project_pipeline q JOIN project_plan_reviews r ON r.task_id=q.task_id
                    JOIN github_projects p ON p.id=q.project_id
                    WHERE q.project_id=? AND q.number=? AND p.last_success_at>=?
                      AND q.stage IN ('OWNER_DECISION','MANUAL') AND q.rework_round=2
                      AND NOT r.passed AND r.target_criterion IS NULL
                    """, (rs, i) -> new Target(rs.getObject(1, UUID.class), rs.getInt(2), rs.getString(3),
                    rs.getString(4)), project.id(), number, window.freshSince(Instant.now()));
            if (rows.isEmpty()) return "Адресная правка доступна один раз после двух доработок. "
                    + "Проверьте /progress " + number + " и свежесть /project.";
            var target = rows.getFirst();
            var fixes = AnalysisDocument.decode(json, target.report()).path("checks").valueStream()
                    .filter(item -> item.path("n").asInt() == criterion)
                    .flatMap(item -> PlanReview.required(item).stream()).toList();
            if (fixes.isEmpty()) return "Нет блокирующих замечаний по К" + criterion + ". Проверьте /review " + number + ".";
            String action = "TARGET_REVISION";
            // The review ID pins the exact draft, Issue revision and approval. A manual answer invalidates a preview.
            String signature = number + ":" + target.review() + ":" + target.stage() + ":" + criterion;
            if (code == null) {
                int challenge = preview(project.id(), request, action, signature);
                return "Адресная доработка · " + request.repository() + " · №" + number + " · ред. "
                        + target.revision() + " · К" + criterion + "\n" + String.join("\n", fixes)
                        + "\nМеняется только проверка К" + criterion + " и её ожидание. Ревью охватит весь план."
                        + "\nДо двух фоновых вызовов. Повторных попыток не будет."
                        + "\nДля подтверждения в этом чате в течение 10 минут отправьте"
                        + "\n/revise " + number + " " + criterion + " " + challenge;
            }
            if (!consume(project.id(), request, action, signature, code)) {
                return "Код недействителен или решение изменилось. Повторите /revise " + number + " " + criterion + ".";
            }
            if (!recordAction(project.id(), request, action, signature)) return "Это сообщение уже обработано.";
            int changed = db.update("""
                    UPDATE project_plan_reviews SET target_criterion=? WHERE task_id=? AND target_criterion IS NULL
                    """, criterion, target.review());
            if (changed != 1) throw new IllegalStateException("Review already targeted");
            return "Разрешена одна адресная доработка К" + criterion + " и независимое ревью. "
                    + "Запуск по расписанию и бюджету · /progress " + number;
        });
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
                int challenge = preview(project.id(), request, action, signature);
                return new Result(items, challenge, 0, null);
            }
            if (!consume(project.id(), request, action, signature, code)) {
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
