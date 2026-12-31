package com.aiassistant.project;

import com.aiassistant.contracts.common.ContractException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.aiassistant.project.PullRequestFlow.*;

@Component
class ProjectDelivery {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ProjectWindow window;
    private final DeliveryGitHub api;
    private final PullRequestFlow flow;
    private final boolean enabled,autoMerge;
    private final java.util.concurrent.ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("project-delivery").factory());

    ProjectDelivery(JdbcTemplate db,ObjectMapper json,ProjectWindow window,DeliveryGitHub api,PullRequestFlow flow,
                    @Value("${assistant.task.worker.enabled:false}") boolean worker,
                    @Value("${assistant.project.delivery-enabled:false}") boolean enabled,
                    @Value("${assistant.project.auto-merge:false}") boolean autoMerge) {
        this.db=db;
        this.json=json;
        this.window=window;
        this.api=api;
        this.flow=flow;
        this.enabled=enabled && worker && window.codeReviewEnabled();
        this.autoMerge=autoMerge;
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (!enabled || !api.configured()) return;
        timer.scheduleWithFixedDelay(()->{
            try { tick(); }
            catch(RuntimeException e) {
                LoggerFactory.getLogger(ProjectDelivery.class).warn("PR poll deferred ({})",e.getClass().getSimpleName());
            }
        },20,60,TimeUnit.SECONDS);
    }
    @PreDestroy void stop() {timer.shutdownNow();}

    void tick() {
        var now=Instant.now();
        if (!enabled || !api.configured() || window.waitReason(now)!=null) return;
        db.update("""
                INSERT INTO project_pull_requests(review_id,project_id,number,revision,decision_version,base_sha,head_sha)
                SELECT q.review_id,q.project_id,q.number,q.revision,q.decision_version,q.base_sha,q.head_sha
                FROM project_reviewed_code q JOIN github_projects p ON p.id=q.project_id
                WHERE p.owner_id=? AND lower(p.repository)=lower(?) AND NOT p.paused
                    AND p.sync_token IS NULL AND p.last_error IS NULL AND p.last_success_at>=?
                ON CONFLICT DO NOTHING
                """,window.owner(),window.repository(),window.freshSince(now));
        UUID lease=UUID.randomUUID();
        var rows=db.query("""
                WITH candidate AS (
                    SELECT r.review_id FROM project_pull_requests r JOIN github_projects p ON p.id=r.project_id
                    WHERE p.owner_id=? AND lower(p.repository)=lower(?) AND NOT p.paused AND p.sync_token IS NULL
                      AND p.last_error IS NULL AND p.last_success_at>=? AND r.next_poll<=now()
                      AND r.phase NOT IN ('VERIFIED','CLOSED','BLOCKED')
                      AND (r.pull_request IS NOT NULL OR EXISTS (SELECT 1 FROM project_reviewed_code q WHERE q.review_id=r.review_id))
                    ORDER BY r.next_poll,r.number LIMIT 1 FOR UPDATE OF r SKIP LOCKED
                ), claimed AS (
                    UPDATE project_pull_requests r SET lease=?,next_poll=now()+interval '6 minutes'
                    FROM candidate c WHERE r.review_id=c.review_id RETURNING r.*
                )
                SELECT r.review_id,p.repository,p.github_id,i.github_id,v.content::text,l.dev_review,
                       r.number,r.revision,r.decision_version,r.base_sha,r.head_sha,r.pull_request,r.phase,r.detail,r.published_at
                FROM claimed r JOIN github_projects p ON p.id=r.project_id
                JOIN project_task_links l ON l.task_id=r.review_id
                JOIN project_issues i ON i.project_id=r.project_id AND i.number=r.number
                JOIN project_issue_versions v ON v.project_id=i.project_id AND v.number=i.number AND v.revision=r.revision
                """,(rs,i)->new Work(rs.getObject(1,UUID.class),lease,rs.getString(2),rs.getLong(3),
                        rs.getLong(4),AnalysisDocument.decode(json,rs.getString(5)),
                        new DevelopmentGit.Target(rs.getObject(6,UUID.class),rs.getInt(7),rs.getInt(8),rs.getLong(9),
                                rs.getString(10),rs.getString(11)),rs.getInt(12),rs.getString(13),rs.getString(14),
                        rs.getTimestamp(15)==null?null:rs.getTimestamp(15).toInstant()),
                window.owner(),window.repository(),window.freshSince(now),lease);
        if (rows.isEmpty()) return;
        var w=rows.getFirst();
        try {
            var result=flow.poll(w,autoMerge,merging->guard(w,merging));
            save(w,result);
        } catch (DeliveryGitHub.Unavailable unavailable) {
            db.update("""
                    UPDATE project_pull_requests SET lease=NULL,updated_at=now(),next_poll=now()+interval '3 minutes',
                      detail=CASE WHEN phase='MERGING' THEN 'Ответ на слияние потерян. Сверяю PR без повторной отправки.'
                                  ELSE 'GitHub недоступен. Проверьте права токена. Повтор через 3 минуты.' END
                    WHERE review_id=? AND lease=?
                    """,w.review(),w.lease());
        } catch (ContractException conflict) {
            save(w,new Result(w.pr()==0?"BLOCKED":"OWNER",w.pr(),"Локальная версия изменилась.",null,null));
        }
    }

    private void guard(Work w,boolean merging) {
        var now=Instant.now();
        if (window.waitReason(now)!=null) throw new DeliveryGitHub.Unavailable();
        // Persist intent before the merge request. On a timeout only reconcile the remote PR.
        int updated=db.update("""
                UPDATE project_pull_requests r SET phase=CASE WHEN ? THEN 'MERGING' ELSE r.phase END,
                    detail=CASE WHEN ? THEN 'Сверяю результат слияния с GitHub.' ELSE r.detail END
                FROM project_reviewed_code q JOIN github_projects p ON p.id=q.project_id
                WHERE q.review_id=r.review_id AND r.review_id=? AND r.lease=? AND r.next_poll>now()
                    AND q.base_sha=r.base_sha AND q.head_sha=r.head_sha AND q.decision_version=r.decision_version
                    AND p.owner_id=? AND lower(p.repository)=lower(?) AND NOT p.paused AND p.sync_token IS NULL
                    AND p.last_error IS NULL AND p.last_success_at>=?
                """,merging,merging,w.review(),w.lease(),window.owner(),window.repository(),window.freshSince(now));
        if (updated!=1) throw new DeliveryGitHub.Unavailable();
    }

    private void save(Work w,Result result) {
        var run=result.run();
        int updated=db.update("""
                UPDATE project_pull_requests SET phase=?,pull_request=nullif(?,0),detail=?,lease=NULL,
                    run_id=coalesce(?,run_id),attempt=coalesce(?,attempt),merge_sha=coalesce(?,merge_sha),
                    updated_at=now(),published_at=CASE WHEN ?>0 THEN coalesce(published_at,now()) END,
                    next_poll=now()+CASE WHEN ? IN ('OWNER','GREEN','MERGED') THEN interval '10 minutes' ELSE interval '1 minute' END
                WHERE review_id=? AND lease=?
                """,result.phase(),result.pr(),result.detail(),run==null?null:run.id(),run==null?null:run.attempt(),
                result.merged(),result.pr(),result.phase(),w.review(),w.lease());
        if (updated==1 && "MERGED".equals(result.phase())) confirm(w.review());
    }

    // Closing an issue creates a new revision. Permit only that one state transition and
    // bind evidence to the exact closed revision used by project_finished.
    void confirm(UUID review) {
        db.update("""
                WITH receipt AS (
                    INSERT INTO project_deliveries(project_id,number,revision,pull_request,merge_commit)
                    SELECT r.project_id,r.number,b.revision,r.pull_request,r.merge_sha FROM project_pull_requests r
                    JOIN github_projects p ON p.id=r.project_id
                    JOIN project_issue_versions v ON v.project_id=r.project_id AND v.number=r.number AND v.revision=r.revision
                    JOIN project_backlog b ON b.project_id=r.project_id AND b.number=r.number
                    WHERE r.review_id=? AND r.phase='MERGED' AND r.merge_sha IS NOT NULL AND b.revision=r.revision+1
                        AND p.owner_id=? AND lower(p.repository)=lower(?) AND NOT p.paused AND p.sync_token IS NULL
                        AND p.last_error IS NULL AND p.last_success_at>=?
                        AND v.decision='APPROVED' AND v.decision_version=r.decision_version
                        AND b.content->>'state'='closed' AND b.content->>'stateReason'='completed'
                        AND b.content-'state'-'stateReason'=v.content-'state'-'stateReason'
                    ON CONFLICT DO NOTHING RETURNING project_id,number
                )
                UPDATE project_pull_requests r SET phase='VERIFIED',updated_at=now(),detail='Слияние и закрытие Issue подтверждены.'
                FROM receipt d WHERE r.project_id=d.project_id AND r.number=d.number AND r.review_id=?
                """,review,window.owner(),window.repository(),window.freshSince(Instant.now()),review);
    }

    String show(UUID owner,String repo,int issue) {
        var rows=db.query("""
                SELECT q.stage,r.phase,r.detail,r.pull_request,r.head_sha,r.base_sha,r.run_id,r.attempt,r.merge_sha,
                       EXISTS(SELECT 1 FROM project_context_requests req WHERE req.task_id=q.task_id) AS needs_files
                FROM project_pipeline q JOIN github_projects p ON p.id=q.project_id
                LEFT JOIN LATERAL (SELECT r.* FROM project_pull_requests r WHERE r.project_id=q.project_id
                    AND r.number=q.number ORDER BY r.created_at DESC LIMIT 1) r ON true
                WHERE p.owner_id=? AND lower(p.repository)=lower(?) AND q.number=?
                """,(rs,i)->{
            String phase=rs.getString("phase");
            if(phase==null) {
                String stage=rs.getString("stage");
                String reason=switch(stage) {
                    case "DEVELOPMENT_BLOCKED" -> rs.getBoolean("needs_files")
                            ? "Sol запросил дополнительные файлы" : "разработка остановлена";
                    case "DEVELOPMENT" -> "идёт разработка и локальная проверка";
                    case "REVIEW" -> "нет итогового одобрения кода";
                    case "CODE_BLOCKED" -> "требуется разбор замечаний Astra";
                    case "CODE_REVIEWED" -> "код одобрен Astra (CODE_REVIEWED)";
                    case "BACKLOG" -> "задача не одобрена";
                    case "CLOSED" -> "задача закрыта";
                    default -> "публикация ещё не началась";
                };
                return "PR пока нет · "+reason+" · /progress "+issue;
            }
            var out=new StringBuilder("Задача №").append(issue).append(" · ").append(phase)
                    .append("\n").append(rs.getString("detail")).append("\nБаза ").append(rs.getString("base_sha"),0,10)
                    .append(" · код ").append(rs.getString("head_sha"),0,10);
            String link="https://github.com/"+repo;
            if(rs.getInt("pull_request")>0) out.append("\n").append(link).append("/pull/").append(rs.getInt("pull_request"));
            if(rs.getLong("run_id")>0) out.append("\n").append(link).append("/actions/runs/").append(rs.getLong("run_id"))
                    .append("/attempts/").append(rs.getInt("attempt"));
            if(rs.getString("merge_sha")!=null) out.append("\n").append(link).append("/commit/").append(rs.getString("merge_sha"));
            return out.toString();
        },owner,repo,issue);
        if (rows.isEmpty()) return "Задача не найдена.";
        String config=!enabled?"Публикация выключена.":!api.configured()?"Для публикации нужен PROJECT_DELIVERY_TOKEN."
                :issue==1?"Публикация включена. G01 требует решения владельца, автослияние исключено."
                :autoMerge?"Для подходящих задач автослияние включено.":"Автослияние выключено.";
        return rows.getFirst()+"\n"+config;
    }
}
