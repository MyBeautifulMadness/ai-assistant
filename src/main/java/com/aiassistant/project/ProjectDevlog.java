package com.aiassistant.project;

import com.aiassistant.interfaces.telegram.TelegramClient;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.*;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Immutable daily snapshots and independent delivery receipts. */
@Component
class ProjectDevlog {
    private final JdbcTemplate db;
    private final ProjectWindow window;
    private final DevlogReport reports;
    private final DevlogPages pages;
    private final ObjectProvider<TelegramClient> telegram;
    private final ZoneId zone;
    private final boolean publishPages,worker;
    private final String channel;
    private final LocalDate first;
    private final LocalTime at;
    private final java.util.concurrent.ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("project-devlog").factory());

    ProjectDevlog(JdbcTemplate db, ProjectWindow window, DevlogReport reports, DevlogPages pages,
                  ObjectProvider<TelegramClient> telegram, @Value("${assistant.budget.zone}") String zone,
                  @Value("${assistant.project.devlog-from:}") String first,
                  @Value("${assistant.project.devlog-time:23:30}") String at,
                  @Value("${assistant.project.devlog-pages:false}") boolean publishPages,
                  @Value("${assistant.project.devlog-channel:}") String channel,
                  @Value("${assistant.task.worker.enabled:false}") boolean worker) {
        this.db=db;
        this.window=window;
        this.reports=reports;
        this.pages=pages;
        this.telegram=telegram;
        this.zone=ZoneId.of(zone);
        this.publishPages=publishPages;
        this.channel=channel.strip();
        this.first=first.isBlank()?null:LocalDate.parse(first);
        this.at=LocalTime.parse(at);
        this.worker=worker;
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if(!worker || !window.enabled() || first==null || !publishPages && channel.isEmpty()) return;
        timer.scheduleWithFixedDelay(()->{
            try {tick(Instant.now());}
            catch(InterruptedException e) {Thread.currentThread().interrupt();}
            catch(RuntimeException e) {
                LoggerFactory.getLogger(ProjectDevlog.class).warn("Devlog deferred ({})",e.getClass().getSimpleName());
            }
        },15,60,TimeUnit.SECONDS);
    }

    @PreDestroy void stop() {timer.shutdownNow();}

    private UUID project(UUID owner,String repo,boolean active) {
        return db.query("""
                SELECT id FROM github_projects WHERE owner_id=? AND lower(repository)=lower(?)
                    AND github_id IS NOT NULL AND (NOT ? OR NOT paused)
                """,(r,i)->r.getObject(1,UUID.class),owner,repo,active).stream().findFirst().orElse(null);
    }

    String show(UUID owner,String repo,String arg) {
        LocalDate today=LocalDate.now(zone);
        LocalDate day;
        try {
            day=arg.isBlank()?today:arg.equalsIgnoreCase("вчера")?today.minusDays(1):LocalDate.parse(arg);
            if(day.isAfter(today) || day.getYear()<2000) throw new DateTimeException("date");
        } catch(DateTimeException e) {return "Укажите прошедшую дату или сегодня в формате /devlog YYYY-MM-DD.";}
        UUID project=project(owner,repo,false);
        if(project==null) return "Дождитесь синхронизации проекта · /sync.";
        var saved=db.query("SELECT body FROM project_devlogs WHERE project_id=? AND day=?",
                (r,i)->r.getString(1),project,day);
        String body=saved.isEmpty()?reports.render(project,repo,day,zone):saved.getFirst();
        if(!DevlogReport.safe(repo,body)) return "Публикация заблокирована фильтром данных.";
        StringBuilder text=new StringBuilder(body).append("\n\n")
                .append(saved.isEmpty()?"Предпросмотр":"Сохранённая запись");
        if(first==null || !worker || !window.enabled() || !publishPages && channel.isEmpty()) text.append(" · автопубликация выключена");
        else if(day.isBefore(first)) text.append(" · до начала публикаций");
        else text.append(" · ежедневно в ").append(at).append(" · ").append(zone);
        var states=db.query("SELECT destination,CASE WHEN live_at IS NOT NULL THEN 'LIVE' ELSE state END FROM project_devlog_outbox WHERE project_id=? AND day=?",
                (r,i)->Map.entry(r.getString(1),r.getString(2)),project,day);
        for(String dest:List.of("PAGES","TELEGRAM")) {
            boolean web=dest.equals("PAGES");
            boolean enabled=web?publishPages:!channel.isEmpty();
            String state=states.stream().filter(s->s.getKey().equals(dest)).map(Map.Entry::getValue).findFirst().orElse("");
            text.append(web?"\nGitHub Pages · ":"\nTelegram · ").append(switch(state) {
                case "SENT" -> web?"отправлено в gh-pages · жду появления на сайте":"опубликовано";
                case "LIVE" -> "опубликовано\n"+DevlogPages.url(repo,day);
                case "SENDING" -> "отправка";
                case "UNCERTAIN" -> "нужна сверка с каналом, повтор остановлен";
                case "BLOCKED" -> "остановлено, проверьте настройки";
                case "RETRY" -> "ожидает повтора";
                default -> enabled?"ожидает публикации":"не подключён";
            });
        }
        return text.toString();
    }

    void tick(Instant now) throws InterruptedException {
        String repo=window.repository();
        if(first==null || !worker || repo.isEmpty()) return;
        UUID project=project(window.owner(),repo,true);
        if(project==null) return;
        var local=now.atZone(zone);
        LocalDate through=local.toLocalDate().minusDays(local.toLocalTime().isBefore(at)?1:0);
        if(through.isBefore(first)) return;
        LocalDate next=db.queryForObject("SELECT coalesce(max(day)+1,?::date) FROM project_devlogs WHERE project_id=?",
                LocalDate.class,first,project);
        if(next.isBefore(first)) next=first;
        if(!next.isAfter(through) && !Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM tasks t JOIN project_task_links l ON l.task_id=t.id
                   WHERE l.project_id=? AND t.status='RUNNING' AND t.started_at<?)
                """,Boolean.class,project,java.sql.Timestamp.from(next.plusDays(1).atStartOfDay(zone).toInstant())))) {
            var body=reports.render(project,repo,next,zone);
            if(!DevlogReport.safe(repo,body)) {
                LoggerFactory.getLogger(ProjectDevlog.class).warn("Devlog blocked by public data filter for {}",next);
            } else db.update("INSERT INTO project_devlogs(project_id,day,body) VALUES(?,?,?) ON CONFLICT DO NOTHING",project,next,body);
        }
        if(publishPages) deliver(project,repo,"PAGES",repo,through);
        if(!channel.isEmpty()) deliver(project,repo,"TELEGRAM",channel,through);
        if(publishPages) verifySite(project,repo);
    }

    private record Job(LocalDate day,String body) {}

    private void verifySite(UUID project,String repo) throws InterruptedException {
        var pending=db.query("""
                SELECT o.day,d.body FROM project_devlog_outbox o JOIN project_devlogs d USING(project_id,day)
                WHERE o.project_id=? AND o.destination='PAGES' AND o.target=? AND o.state='SENT'
                  AND o.live_at IS NULL AND o.next_attempt<=now() ORDER BY o.day DESC LIMIT 1
                """,(r,i)->new Job(r.getObject(1,LocalDate.class),r.getString(2)),project,repo);
        if(pending.isEmpty()) return;
        var job=pending.getFirst();
        boolean live=pages.live(repo,job.day,job.body);
        db.update("""
                UPDATE project_devlog_outbox SET live_at=CASE WHEN ? THEN now() END,
                  next_attempt=now()+CASE WHEN updated_at<now()-interval '1 hour' THEN interval '1 hour' ELSE interval '2 minutes' END
                WHERE project_id=? AND day=? AND destination='PAGES' AND state='SENT' AND live_at IS NULL
                """,live,project,job.day);
    }
    private void deliver(UUID project,String repo,String dest,String target,LocalDate through) throws InterruptedException {
        boolean web=dest.equals("PAGES");
        db.update("""
                INSERT INTO project_devlog_outbox(project_id,day,destination,target)
                SELECT project_id,day,?,? FROM project_devlogs WHERE project_id=? AND day BETWEEN ? AND ?
                ON CONFLICT DO NOTHING
                """,dest,target,project,first,through);
        // A crash between sendMessage and a receipt cannot safely be retried. Git is idempotent.
        db.update("""
                UPDATE project_devlog_outbox SET state=?,updated_at=now() WHERE project_id=? AND destination=?
                  AND state='SENDING' AND updated_at<now()-interval '12 minutes'
                """,web?"RETRY":"UNCERTAIN",project,dest);
        UUID attempt=UUID.randomUUID();
        var rows=db.query("""
                WITH candidate AS (
                  SELECT day FROM project_devlog_outbox WHERE project_id=? AND destination=? AND target=?
                    AND day BETWEEN ? AND ? AND state IN ('WAITING','RETRY','SENDING')
                  ORDER BY day LIMIT 1
                )
                UPDATE project_devlog_outbox o SET state='SENDING',attempt=?,attempts=attempts+1,updated_at=now()
                FROM project_devlogs d,github_projects p
                WHERE o.project_id=? AND o.destination=? AND o.target=? AND o.day=(SELECT day FROM candidate)
                    AND o.state IN ('WAITING','RETRY') AND o.next_attempt<=now()
                    AND d.day=o.day AND d.project_id=o.project_id AND p.id=o.project_id AND NOT p.paused
                RETURNING o.day,d.body
                """,(r,i)->new Job(r.getObject(1,LocalDate.class),r.getString(2)),project,dest,target,first,through,
                attempt,project,dest,target);
        if(rows.isEmpty()) return;
        var job=rows.getFirst();
        String state="BLOCKED", receipt=null;
        long delay=300;
        if(DevlogReport.safe(repo,job.body)) {
            try {
                if(web) {
                    receipt=pages.publish(repo,job.day,job.body);
                    state="SENT";
                    delay=0;
                } else {
                    var bot=telegram.getIfAvailable();
                    if(bot==null) state="RETRY";
                    else {
                        var sent=bot.postDevlog(channel,job.body);
                        state=sent.state();
                        receipt=sent.receipt();
                        delay=sent.delay();
                    }
                }
            } catch(java.io.IOException e) {state="RETRY";}
            catch(IllegalArgumentException e) {state="BLOCKED";}
            catch(RuntimeException e) {state=web?"RETRY":"UNCERTAIN";}
        }
        db.update("""
                UPDATE project_devlog_outbox SET state=?,receipt=?,updated_at=now(),
                    next_attempt=now()+? * interval '1 second'
                WHERE project_id=? AND day=? AND destination=? AND attempt=?
                """,state,receipt,delay,project,job.day,dest,attempt);
    }
}
