package com.aiassistant.project;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;

/** Only typed aggregates and fixed phrases cross the public boundary. Never render model prose or log lines. */
@Component
class DevlogReport {
    private final JdbcTemplate db;
    DevlogReport(JdbcTemplate db) { this.db=db; }

    private static final Pattern LEAK=Pattern.compile(
            "(?i)@|(?:gh[pousr]_|github_pat_|sk-|AKIA|-----BEGIN |bearer\\s|token[=:]|password[=:])"
            + "|\\d{6,}:[\\w-]{20,}|[a-z]:[\\\\/]|/(?:home|users|mnt|tmp)/|[<>\\\\]|\\p{Cf}|[\\p{Cc}&&[^\\n]]"
            + "|\\b[\\da-f]{8}-(?:[\\da-f]{4}-){3}[\\da-f]{12}\\b|\\+\\d[\\d ()-]{8,}");
    static boolean safe(String repository,String body) {
        if (!repository.matches("[A-Za-z0-9-]{1,39}/[A-Za-z0-9_.-]{1,100}") || repository.contains("..")
                || body.isBlank() || body.length()>3800) return false;
        String plain=body.replaceAll("https://github\\.com/"+Pattern.quote(repository)
                +"/(?:issues|pull)/[1-9][0-9]*(?=\\s|$)","");
        return !plain.contains("://") && !LEAK.matcher(plain).find();
    }

    private record Cost(long calls,long input,long cached,long output,BigDecimal usd,long unknown) {}
    private static String count(long value) {return String.format(Locale.US,"%,d",value).replace(',',' ');}
    private static String issue(String repo,int n) {return "https://github.com/"+repo+"/issues/"+n;}
    static String label(LocalDate day) {return day.format(DateTimeFormatter.ofPattern("dd.MM.yyyy"));}

    String render(UUID project,String repo,LocalDate day,ZoneId zone) {
        var start=Timestamp.from(day.atStartOfDay(zone).toInstant());
        var end=Timestamp.from(day.plusDays(1).atStartOfDay(zone).toInstant());
        var cost=db.queryForObject("""
                SELECT count(*) FILTER(WHERE c.state='SETTLED'),coalesce(sum(input_tokens),0),
                  coalesce(sum(cached_tokens),0),coalesce(sum(output_tokens),0),coalesce(sum(cost_usd),0),
                  count(*) FILTER(WHERE c.state IN ('UNKNOWN','HELD'))
                FROM llm_budget_calls c JOIN (SELECT project_id,task_id FROM project_task_links
                    UNION ALL SELECT project_id,task_id FROM project_idea_runs) l ON l.task_id=c.task_id
                WHERE l.project_id=? AND c.budget_day=? AND c.workload='BACKGROUND' AND c.state<>'REJECTED'
                """,(r,i)->new Cost(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getBigDecimal(5),r.getLong(6)),project,day);
        var tasks=db.query("""
                SELECT l.number,count(*) FILTER(WHERE t.status='FAILED') failures,
                  count(*) FILTER(WHERE l.stage IN ('ANALYSIS','PLAN_REVISION') AND a.markdown IS NOT NULL) plans,
                  count(c.task_id) code_parts,count(*) FILTER(WHERE c.verdict='APPROVED') code_passed,
                  count(*) FILTER(WHERE c.verdict='CHANGES' AND l.code_round<2) code_changes,
                  count(*) FILTER(WHERE c.verdict='OWNER' OR c.verdict='CHANGES' AND l.code_round=2) code_blocked,
                  count(v.task_id) reviews, count(*) FILTER(WHERE v.passed) approvals,
                  count(DISTINCT s.commit_sha) FILTER(WHERE s.files<>'[]'::jsonb) commits,
                  bool_or(s.files @> '["scripts/collect-coverage.py"]' OR s.files @> '["scripts/compare-coverage.py"]') coverage,
                  bool_or(s.files @> '[".github/workflows/pr-checks.yml"]') ci,
                  bool_or(s.files @> '["tests/prepare_admission_fixture.py"]' OR s.files @> '["tests/pr-admission.md"]') fixture,
                  bool_or(s.files::text LIKE '%"game/Client/%') client,
                  bool_or(s.files::text LIKE '%"game/Rules/%') rules,
                  bool_or(s.files::text LIKE '%"tests/%') tests,
                  count(*) FILTER(WHERE s.outcome IN ('REPAIR','BLOCKED') AND req.task_id IS NULL) problems,
                  bool_or(s.outcome='PASSED' AND s.check_version<4) legacy,
                  bool_or(s.outcome='PASSED' AND s.check_version>=4) passed
                FROM project_task_links l JOIN tasks t ON t.id=l.task_id
                LEFT JOIN project_development_steps s ON s.task_id=t.id
                LEFT JOIN project_context_requests req ON req.task_id=t.id
                LEFT JOIN project_analyses a ON a.task_id=t.id
                LEFT JOIN project_plan_reviews v ON v.task_id=t.id
                LEFT JOIN project_code_reviews c ON c.task_id=t.id
                WHERE l.project_id=? AND t.finished_at>=? AND t.finished_at<?
                GROUP BY l.number ORDER BY l.number
                """,(r,i)->{
            var work=new ArrayList<String>();
            if(r.getInt("plans")>0) work.add("Подготовлено версий плана — "+r.getInt("plans")+".");
            if(r.getInt("reviews")>0) work.add("Ревью плана — "+r.getInt("reviews")+", одобрений — "+r.getInt("approvals")+".");
            int commits=r.getInt("commits");
            if(commits>0) work.add("Локальных коммитов — "+commits+".");
            var areas=new ArrayList<String>();
            if(r.getBoolean("rules")) areas.add("правила игры");
            if(r.getBoolean("client")) areas.add("клиент Godot");
            if(r.getBoolean("coverage")) areas.add("сбор и сравнение покрытия");
            if(r.getBoolean("ci")) areas.add("проверки PR в GitHub Actions");
            if(r.getBoolean("fixture")) areas.add("контрольные сценарии допуска");
            if(r.getBoolean("tests")) areas.add("тесты");
            if(!areas.isEmpty()) work.add("В работе — "+String.join(", ",areas)+".");
            if(r.getBoolean("legacy")) work.add("Нужна повторная проверка покрытия.");
            if(r.getBoolean("passed")) work.add("Локальные проверки пройдены."
                    +(r.getInt("code_parts")==0 ? " Следующий этап — ревью кода." : ""));
            if(r.getInt("code_parts")>0) work.add("Ревью кода — частей "+r.getInt("code_parts")
                    +", возвратов на доработку "+r.getInt("code_changes")+", одобрений "+r.getInt("code_passed")
                    +", остановок для разбора "+r.getInt("code_blocked")+".");
            if(r.getInt("failures")>0) work.add("Неудачных запусков — "+r.getInt("failures")+".");
            if(r.getInt("problems")>0) work.add("Остановок и возвратов на доработку — "+r.getInt("problems")+".");
            if(work.isEmpty()) work.add("Работа над задачей продолжается.");
            int number=r.getInt("number");
            return "Задача №"+number+"\n"+String.join(" ",work)+"\n"+issue(repo,number);
        },project,start,end);
        var links=db.query("""
                SELECT pull_request FROM project_deliveries WHERE project_id=? AND verified_at>=? AND verified_at<?
                ORDER BY pull_request
                """,(r,i)->"https://github.com/"+repo+"/pull/"+r.getInt(1),project,start,end);
        var published=db.query("""
                SELECT pull_request FROM project_pull_requests WHERE project_id=? AND published_at>=? AND published_at<?
                  AND pull_request IS NOT NULL ORDER BY pull_request
                """,(r,i)->"https://github.com/"+repo+"/pull/"+r.getInt(1),project,start,end);
        int failed=db.queryForObject("""
                SELECT count(*) FROM project_final_rechecks r JOIN project_task_links l ON l.task_id=r.task_id
                JOIN project_development_steps s ON s.task_id=l.task_id
                WHERE l.project_id=? AND r.created_at>=? AND r.created_at<? AND s.outcome<>'PASSED'
                """,Integer.class,project,start,end);
        StringBuilder text=new StringBuilder("Дневник разработки · ").append(label(day)).append("\n").append(repo.split("/")[1]);
        int scans=db.queryForObject("SELECT count(*) FROM project_idea_runs WHERE project_id=? AND scan_day=? AND result IS NOT NULL",
                Integer.class,project,day);
        if(scans>0) text.append("\n\nПроверены возможные дополнения к бэклогу.");
        if(scans==0 && tasks.isEmpty() && links.isEmpty() && published.isEmpty() && failed==0) text.append("\n\nЗа день нет завершённых шагов проекта.");
        if(failed>0) text.append("\n\nПовторная проверка выявила проблемы. Требуется доработка.");
        int shown=0;
        for(var item:tasks) {
            if(text.length()+item.length()>2570) break;
            text.append("\n\n").append(item);
            shown++;
        }
        if(shown<tasks.size()) text.append("\nДругих задач за день — ").append(tasks.size()-shown).append(".");
        if(!published.isEmpty()) {
            text.append("\n\nОпубликованные PR");
            for(var link:published) {
                if(text.length()+link.length()>3000) break;
                text.append("\n").append(link);
            }
        }
        text.append("\n\n").append(links.isEmpty()?"Подтверждённых слияний за день нет.":"Принятые PR");
        int listed=0;
        for(var link:links) {
            if(text.length()+link.length()>3310) break;
            text.append("\n").append(link);
            listed++;
        }
        if(listed<links.size()) text.append("\nДругих PR — ").append(links.size()-listed).append(".");
        text.append("\n\nРасход проекта · вызовов ").append(cost.calls)
                .append("\nВход ").append(count(cost.input)).append(", из кэша ").append(count(cost.cached))
                .append(" · выход ").append(count(cost.output))
                .append("\nВсего ").append(count(cost.input+cost.output)).append(" токенов · $")
                .append(cost.usd.setScale(6,RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()).append(" по тарифам API");
        if(cost.unknown>0) text.append("\nБез подтверждённого расхода — ").append(cost.unknown).append(". Они не включены в сумму.");
        return text.toString();
    }
}
