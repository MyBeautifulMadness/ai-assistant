package com.aiassistant.project;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;

import static com.aiassistant.project.ProjectControls.Request;

/** One confirmation covers exactly the displayed Issue, its blockers and entry into the normal pipeline. */
@Component
class ProjectIdeas {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ProjectWindow window;
    private final ProjectService project;
    private final ProjectControls controls;
    private final DeliveryGitHub api;
    private final ObjectMapper json;

    @Autowired
    ProjectIdeas(JdbcTemplate db, PlatformTransactionManager transactions, ProjectWindow window,
                 ProjectService project, ProjectControls controls, ObjectMapper json,
                 @Value("${assistant.project.issues-token:}") String token) {
        this(db,transactions,window,project,controls,json,new DeliveryGitHub(json,token));
    }

    ProjectIdeas(JdbcTemplate db, PlatformTransactionManager transactions, ProjectWindow window,
                 ProjectService project, ProjectControls controls, ObjectMapper json, DeliveryGitHub api) {
        this.db=db;
        this.tx=new TransactionTemplate(transactions);
        this.window=window;
        this.project=project;
        this.controls=controls;
        this.api=api;
        this.json=json;
    }

    private record Item(int id, BacklogIdea draft, String state, Integer issue, String base) {
        String status() {
            return switch (state) {
                case "PENDING" -> "ждёт решения";
                case "DECLINED" -> "отклонено";
                case "READY" -> "одобрено, ждёт публикации";
                case "POSTING" -> "запрос на публикацию отправляется, повтор заблокирован";
                case "DENIED" -> "GitHub отклонил запрос. Проверьте права Issues и лимиты, затем повторите /accept "+id;
                case "SENT" -> "жду сверки с GitHub";
                case "LINKED" -> "передано в бэклог";
                default -> "нужна ручная проверка GitHub и зависимостей · /sync · /backlog";
            };
        }
        String label() {
            return "Идея №"+id+" · "+draft.title()+"\n"+status()+(issue==null ? "" : " · /issue "+issue);
        }
        String details() {
            return label()+"\n\n"+draft.body()+"\n\nТолько для владельца · "+draft.source()
                    +" · снимок "+base.substring(0,8)+"\n"+draft.reason()+"\n"+draft.estimate()
                    +"\nОценка разработки и ревью по тарифам API, без аналитики.";
        }
        boolean undecided() { return state.equals("PENDING") || state.equals("DENIED"); }
    }

    private List<Item> items(Request req, Integer id, int offset) {
        return db.query("""
                SELECT i.id,i.draft,i.state,i.issue_number,r.base_sha FROM project_ideas i
                JOIN github_projects p ON p.id=i.project_id JOIN project_idea_runs r ON r.task_id=i.task_id
                WHERE p.owner_id=? AND lower(p.repository)=lower(?) AND (?::int IS NULL OR i.id=?)
                ORDER BY i.id DESC LIMIT 9 OFFSET ?
                """,(r,n)->{
            try {
                return new Item(r.getInt(1),json.readValue(r.getString(2),BacklogIdea.class),
                        r.getString(3),r.getObject(4,Integer.class),r.getString(5));
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Invalid stored proposal",e);
            }
        },req.owner(),req.repository(),id,id,offset);
    }

    String list(Request req, int page) {
        var list=items(req,null,Math.multiplyExact(page-1,8));
        String last=db.query("""
                SELECT r.scan_day,coalesce(r.result,t.status) FROM project_idea_runs r
                JOIN github_projects p ON p.id=r.project_id JOIN tasks t ON t.id=r.task_id
                WHERE p.owner_id=? AND lower(p.repository)=lower(?) ORDER BY r.scan_day DESC LIMIT 1
                """,(r,n)->r.getString(1)+" · "+switch (r.getString(2)) {
            case "EMPTY" -> "нет новых задач";
            case "DUPLICATE" -> "пропущен повтор";
            case "UNCHANGED" -> "без изменений, вызов модели пропущен";
            case "PROPOSED" -> "предложение сохранено";
            case "RUNNING" -> "поиск идей";
            case "QUEUED" -> "в очереди";
            default -> "ошибка поиска · проверьте /budget и /project";
        },req.owner(),req.repository()).stream().findFirst().orElse("Проверок ещё нет.");
        var text=new StringBuilder("Предложения агента · ").append(req.repository()).append("\n")
                .append(window.ideasEnabled() ? "Sol · до одной проверки в сутки после одобренных задач."
                        : "Поиск выключен · PROJECT_IDEAS_ENABLED и PROJECT_SCHEDULER_ENABLED.")
                .append("\n").append(last);
        if (window.ideasEnabled() && list.isEmpty() && page==1)
            text.append("\nПоиск ждёт свободной очереди, свежего снимка и бюджета · /progress · /budget");
        for (var item:list.stream().limit(8).toList()) text.append("\n\n").append(item.label());
        if (list.size()>8) text.append("\n/ideas ").append(page+1);
        return text.append(list.isEmpty() ? "\nПредложений на этой странице нет." : "\n\n/idea номер — подробности").toString();
    }

    String command(Request req,String cmd,String arg) {
        if (cmd.equals("/ideas")) return list(req,arg.isBlank()?1:ProjectCommands.positive(arg));
        var args=arg.split("\\s+");
        if (arg.isBlank() || args.length>2 || !args[0].matches("[1-9][0-9]{0,8}")
                || (args.length==2 && (cmd.equals("/idea") || !args[1].matches("[1-9][0-9]{5}"))))
            return "Укажите номер предложения · /ideas · /idea 1 · /accept 1 · /decline 1";
        int id=Integer.parseInt(args[0]);
        return tx.execute(status->{
            var locked=controls.lock(req);
            var items=items(req,id,0);
            if (items.isEmpty()) return "Такого предложения нет · /ideas";
            var item=items.getFirst();
            if (cmd.equals("/idea")) return item.details()+(item.undecided()
                    ? "\n\n/accept "+id+" — опубликовать и одобрить\n/decline "+id+" — отклонить" : "");
            if (!item.undecided()) return item.label();
            boolean accept=cmd.equals("/accept");
            if (accept) {
                if (!window.ideasEnabled() || locked.paused()) return "Проверьте /project и PROJECT_IDEAS_ENABLED.";
                if (!api.configured()) return "Для публикации нужен PROJECT_ISSUES_TOKEN с правом записи Issues.";
                if (!locked.synced() || !fresh(locked.id())) return "Сначала обновите данные · /sync";
                if (!valid(locked.id(),item.draft)) return "Задача уже есть или зависимость недоступна · /backlog";
            }
            String action=accept ? "ACCEPT_IDEA" : "DECLINE_IDEA";
            String signature=id+":"+item.state+":"+item.base+":"+item.draft;
            if (args.length==1) {
                int code=controls.preview(locked.id(),req,action,signature);
                return item.details()+"\n\n"+(accept ? "Создать Issue в "+req.repository()
                        +" и одобрить эту редакцию для автономной разработки после сверки зависимостей."
                        : "Отклонить предложение без публикации.")
                        +"\nПодтвердите в этом интерфейсе в течение 10 минут\n"+cmd+" "+id+" "+code;
            }
            if (!controls.consume(locked.id(),req,action,signature,Integer.parseInt(args[1]))
                    || !controls.recordAction(locked.id(),req,action,"idea:"+id))
                return "Код недействителен или решение уже обработано · /idea "+id;
            db.update("UPDATE project_ideas SET state=?,decided_at=now(),notice_token=NULL,notified_at=NULL,retry_at=NULL WHERE id=?",
                    accept?"READY":"DECLINED",id);
            return accept ? "Идея №"+id+" одобрена. После публикации проверю карточку и зависимости · /idea "+id
                    : "Идея №"+id+" отклонена. Публикации не будет.";
        });
    }

    private boolean fresh(UUID id) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT NOT paused AND sync_token IS NULL AND last_error IS NULL AND last_success_at>=?
                FROM github_projects WHERE id=?
                """,Boolean.class,window.freshSince(Instant.now()),id));
    }

    private boolean valid(UUID projectId,BacklogIdea draft) {
        var numbers=new HashSet<Integer>();
        var titles=db.query("""
                SELECT number,decision,content->>'title' FROM project_backlog WHERE project_id=?
                """,(r,n)->{
            if (!"REJECTED".equals(r.getString(2))) numbers.add(r.getInt(1));
            return r.getString(3);
        },projectId);
        return numbers.containsAll(draft.blockedBy()) && titles.stream().noneMatch(draft::overlaps);
    }

    // Mark POSTING durably BEFORE sending. A timeout/crash must never lead to a second Issue.
    void publishOne() {
        if (!window.ideasEnabled() || window.waitReason(Instant.now())!=null) return;
        var req=new Request(window.owner(),window.repository(),null);
        db.update("""
                UPDATE project_ideas i SET state='HOLD' FROM github_projects p WHERE p.id=i.project_id
                AND p.owner_id=? AND lower(p.repository)=lower(?) AND i.state='POSTING'
                AND i.decided_at<now()-interval '10 minutes'
                """,req.owner(),req.repository());
        record Pending(int id,boolean verifyOnly) {}
        var pending=db.query("""
                SELECT i.id,i.state='SENT' FROM project_ideas i JOIN github_projects p ON p.id=i.project_id
                WHERE p.owner_id=? AND lower(p.repository)=lower(?) AND NOT p.paused AND p.sync_token IS NULL
                    AND (i.state='READY' OR (i.state='SENT' AND p.last_error IS NULL
                         AND p.last_attempt_at<=now()-interval '20 seconds'))
                """,(r,n)->new Pending(r.getInt(1),r.getBoolean(2)),req.owner(),req.repository());
        if (pending.isEmpty()) return;
        var work=pending.getFirst();
        if (work.verifyOnly()) {
            project.requestSync(req.owner());
            return;
        }
        if (!api.configured()) return;
        project.sync(req.owner());
        var item=tx.execute(status->{
            var p=controls.lock(req);
            var current=items(req,work.id(),0).getFirst();
            if (!fresh(p.id()) || !current.state.equals("READY")) return null;
            boolean ok=valid(p.id(),current.draft);
            db.update("UPDATE project_ideas SET state=?,decided_at=now() WHERE id=?",ok?"POSTING":"HOLD",current.id);
            return ok ? current : null;
        });
        if (item==null) return;
        String repo=req.repository();
        try {
            var created=api.createIssue(repo,item.draft);
            int number=created.path("number").asInt();
            long id=created.path("id").asLong();
            if (number<1 || id<1 || !("https://api.github.com/repos/"+repo).equalsIgnoreCase(created.path("repository_url").asText())
                    || !item.draft.title().equals(created.path("title").asText())
                    || !item.draft.body().equals(created.path("body").asText().replace("\r\n","\n"))) {
                state(item,"HOLD");
                return;
            }
            db.update("UPDATE project_ideas SET issue_number=?,github_id=? WHERE id=?",number,id,item.id);
            for (int blocker:item.draft.blockedBy()) {
                var ids=db.queryForList("""
                        SELECT b.github_id FROM project_backlog b JOIN project_ideas i ON i.project_id=b.project_id
                        JOIN github_projects p ON p.id=b.project_id WHERE i.id=? AND b.number=? AND NOT p.paused
                          AND i.state='POSTING' AND b.decision<>'REJECTED'
                        """,Long.class,item.id,blocker);
                if (ids.size()!=1) { state(item,"HOLD"); return; }
                api.addBlocker(repo,number,ids.getFirst());
            }
            db.update("UPDATE project_ideas SET state='SENT',sent_at=clock_timestamp() WHERE id=? AND state='POSTING'",item.id);
        } catch (DeliveryGitHub.IssueDenied denied) {
            state(item,"DENIED");
            return;
        } catch (RuntimeException failure) {
            state(item,"HOLD");
            return;
        }
        project.requestSync(req.owner());
    }

    private void state(Item item,String state) {
        db.update("UPDATE project_ideas SET state=? WHERE id=? AND state='POSTING'",state,item.id);
    }
}
