package com.aiassistant.project;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.*;

/** Schema 1 of papich-game/pr-checks.yml. Missing, ambiguous and skipped checks never count as a pass. */
final class QualityGate {
    static final String WORKFLOW=".github/workflows/pr-checks.yml";
    static final Map<String,String> JOBS=Map.of(
            "build","Сборка", "format","Форматирование C#", "analyzers","Анализаторы C#",
            "xunit","xUnit", "godot","Сцена Godot без окна", "gitleaks","Gitleaks",
            "coverage","Покрытие PR и базы", "export","Экспорт Windows x64",
            "run-export","Запуск экспорта Windows x64", "admission","Допуск");

    record Pull(String repo,long repoId,int number,String branch,String base,String head) {}
    record Run(long id,int attempt,Instant started,String status,String conclusion) {}
    record Coverage(long covered,long total) {
        String label() { return covered+"/"+total+" ("+String.format(Locale.ROOT,"%.2f",covered*100.0/total)+"%)"; }
    }
    static final class Hold extends RuntimeException {
        Hold(String reason) { super(reason); }
    }

    static void require(boolean valid,String reason) {
        if (!valid) throw new Hold(reason);
    }
    static boolean number(JsonNode node,long expected) {
        return node.isIntegralNumber() && node.canConvertToLong() && node.longValue()==expected;
    }
    static void pull(Pull p,JsonNode pr) {
        require(number(pr.path("number"),p.number()) && number(pr.at("/head/repo/id"),p.repoId())
                && number(pr.at("/base/repo/id"),p.repoId())
                && p.branch().equals(pr.at("/head/ref").asText()) && "main".equals(pr.at("/base/ref").asText())
                && p.head().equals(pr.at("/head/sha").asText()),"Ветка, репозиторий или SHA PR изменились.");
        if (!pr.path("merged").asBoolean()) {
            require("open".equals(pr.path("state").asText()) && pr.path("draft").isBoolean() && !pr.path("draft").asBoolean(),
                    "PR закрыт или переведён в черновик.");
            require(p.base().equals(pr.at("/base/sha").asText()),"База PR изменилась. Нужна повторная проверка.");
        }
    }

    static JsonNode list(JsonNode response,String field) {
        var items=response.path(field);
        require(items.isArray() && number(response.path("total_count"),items.size()),"GitHub вернул неполный список проверок.");
        return items;
    }

    static Run latest(Pull p,JsonNode response) {
        JsonNode chosen=null;
        for (var r : list(response,"workflow_runs")) {
            if (!WORKFLOW.equals(r.path("path").asText())) continue;
            require("pull_request".equals(r.path("event").asText()) && p.head().equals(r.path("head_sha").asText())
                    && p.branch().equals(r.path("head_branch").asText()) && number(r.at("/repository/id"),p.repoId())
                    && number(r.at("/head_repository/id"),p.repoId()) && r.path("id").canConvertToLong()
                    && r.path("id").asLong()>0 && r.path("run_number").isIntegralNumber(),
                    "Не подтверждено происхождение запуска CI.");
            if (chosen==null || r.path("run_number").asLong()>chosen.path("run_number").asLong()) chosen=r;
        }
        if (chosen==null) return null;
        var prs=chosen.path("pull_requests");
        require(prs.isArray() && prs.size()==1 && number(prs.get(0).path("number"),p.number())
                && p.head().equals(prs.get(0).at("/head/sha").asText())
                && p.base().equals(prs.get(0).at("/base/sha").asText())
                && "main".equals(prs.get(0).at("/base/ref").asText()),"Запуск CI не подтверждает обе версии этого PR.");
        var attempt=chosen.path("run_attempt");
        require(attempt.isInt() && attempt.intValue()>0,"Не определена попытка CI.");
        return new Run(chosen.path("id").longValue(),attempt.intValue(),time(chosen.path("run_started_at")),
                chosen.path("status").asText(),chosen.path("conclusion").asText());
    }

    static Instant time(JsonNode n) {
        try {return Instant.parse(n.asText());}
        catch(java.time.DateTimeException e) {throw new Hold("Не подтверждено время запуска или отчёта.");}
    }

    static void jobs(Pull p,Run run,JsonNode response) {
        require("completed".equals(run.status()) && "success".equals(run.conclusion()),"CI не завершён успешно.");
        var remaining=new TreeSet<>(JOBS.values());
        for (var job : list(response,"jobs")) {
            String name=job.path("name").asText();
            require(remaining.remove(name) && number(job.path("run_id"),run.id())
                    && number(job.path("run_attempt"),run.attempt()) && p.head().equals(job.path("head_sha").asText()),
                    "Чужая, повторная или неизвестная проверка CI.");
            require("completed".equals(job.path("status").asText()) && "success".equals(job.path("conclusion").asText()),
                    "Нет успешного результата · "+name);
        }
        require(remaining.isEmpty(),"Отсутствуют проверки · "+String.join(", ",remaining));
    }

    static void allChecks(Pull p,JsonNode checkRuns,JsonNode status) {
        var expected=new HashSet<>(JOBS.values());
        for(var check : list(checkRuns,"check_runs")) {
            require(p.head().equals(check.path("head_sha").asText())
                    && "completed".equals(check.path("status").asText())
                    && "success".equals(check.path("conclusion").asText()),
                    "Есть незавершённые или неуспешные проверки коммита.");
            if ("github-actions".equals(check.at("/app/slug").asText()))
                expected.remove(check.path("name").asText());
        }
        require(expected.isEmpty(),"В списке проверок коммита нет всех заданий GitHub Actions.");
        var statuses=list(status,"statuses");
        require(p.head().equals(status.path("sha").asText())
                && (statuses.isEmpty() || "success".equals(status.path("state").asText())),
                "Дополнительные статусы коммита не подтверждены.");
        for (var item:statuses) require("success".equals(item.path("state").asText()),"Внешняя проверка не прошла.");
    }

    static JsonNode artifact(Pull p,Run run,JsonNode response,String name) {
        JsonNode found=null;
        for (var a : list(response,"artifacts")) {
            if (!name.equals(a.path("name").asText())) continue;
            require(found==null && a.path("expired").isBoolean() && !a.path("expired").asBoolean()
                    && a.path("id").asLong()>0 && number(a.at("/workflow_run/id"),run.id())
                    && number(a.at("/workflow_run/repository_id"),p.repoId())
                    && p.head().equals(a.at("/workflow_run/head_sha").asText())
                    && !time(a.path("created_at")).isBefore(run.started()),
                    "Артефакт устарел или не привязан к этой попытке · "+name);
            found=a;
        }
        require(found!=null,"Нет артефакта · "+name);
        return found;
    }

    static void admission(Pull p, Run r, JsonNode report) {
        require(number(report.path("schema_version"),1) && p.repo().equalsIgnoreCase(report.path("repository").asText())
                && number(report.path("pull_request"),p.number()) && number(report.path("run_id"),r.id())
                && number(report.path("run_attempt"),r.attempt()) && p.head().equals(report.path("head_sha").asText())
                && "main".equals(report.path("base_branch").asText()) && p.base().equals(report.path("base_sha").asText())
                && report.path("admitted").isBoolean() && report.path("admitted").booleanValue()
                && report.path("reasons").isArray() && report.path("reasons").isEmpty(),
                "Отчёт допуска неполный, отрицательный или относится к другой версии.");
        var checks=report.path("checks");
        require(checks.isObject() && checks.size()==JOBS.size()-1,"Неполный набор результатов допуска.");
        JOBS.forEach((key,name)->{
            if (!key.equals("admission")) require("success".equals(checks.path(key).asText()),"Нет допуска · "+name);
        });
    }

    static Coverage coverage(JsonNode report,String sha) {
        require(sha.equals(report.path("sha").asText()) && report.path("files").isArray(),"Нет отчёта покрытия нужного SHA.");
        var files=new HashSet<String>();
        long total=0,covered=0;
        boolean rules=false,client=false;
        for (var file : report.path("files")) {
            String path=file.path("path").asText();
            require(path.matches("game/(Rules|Client)/[^\\\\]+\\.cs") && !path.contains("/../") && files.add(path)
                    && file.path("lines").isArray() && !file.path("lines").isEmpty(),"Некорректный список файлов покрытия.");
            rules |= path.startsWith("game/Rules/");
            client |= path.startsWith("game/Client/");
            var numbers=new HashSet<Integer>();
            for (var line : file.path("lines")) {
                var n=line.path("number");
                require(n.isInt() && n.intValue()>0 && numbers.add(n.intValue()) && line.path("covered").isBoolean(),
                        "Некорректная или повторная строка покрытия.");
                total++;
                if (line.path("covered").booleanValue()) covered++;
            }
        }
        require(client && rules && total>0 && number(report.path("total"),total) && number(report.path("covered"),covered),
                "Не подтверждены итоги покрытия обоих модулей Rules и Client.");
        return new Coverage(covered,total);
    }

    static String compare(Coverage head,Coverage base) {
        String result="PR "+head.label()+" · main "+base.label();
        require(head.covered()*100>=70*head.total(),"Покрытие ниже 70%. "+result);
        require(head.covered()*base.total()>=base.covered()*head.total(),"Покрытие снизилось. "+result);
        return result;
    }

    private QualityGate() {}
}
