package com.aiassistant.project;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

import static com.aiassistant.project.QualityGate.*;

/** One poll. Each write is guarded by a fresh owner decision, review, branch and base check. */
@Component
class PullRequestFlow {
    private final DeliveryGitHub api;
    private final DevelopmentGit git;
    PullRequestFlow(DeliveryGitHub api,DevelopmentGit git) {
        this.api=api;
        this.git=git;
    }

    record Work(UUID review,UUID lease,String repo,long repositoryId,long issueId,JsonNode issue,
                DevelopmentGit.Target target,int pr,String phase,String detail,Instant published) {
        Pull pull(int number) {
            return new Pull(repo,repositoryId,number,target.branch(),target.base(),target.parent());
        }
    }
    record Result(String phase,int pr,String detail,Run run,String merged) {}
    interface Guard {
        void beforeWrite(boolean merging);
    }

    Result poll(Work w,boolean autoMerge,Guard guard) {
        Run run=null;
        try {
            var meta=api.get(w.repo(),"");
            require(number(meta.path("id"),w.repositoryId()) && w.repo().equalsIgnoreCase(meta.path("full_name").asText())
                    && "main".equals(meta.path("default_branch").asText()),"Изменились репозиторий или основная ветка.");
            var tree=git.inspect(w.target());
            if (w.pr()==0) return publish(w,guard);
            var p=w.pull(w.pr());
            var pr=readPull(w,p);
            if (pr.path("merged").asBoolean()) return confirmed(w,pr,tree);
            if ("closed".equals(pr.path("state").asText())) return new Result("CLOSED",w.pr(),"PR закрыт без слияния.",null,null);
            pull(p,pr);
            if ("OWNER".equals(w.phase()) || "MERGING".equals(w.phase()))
                return new Result("OWNER",w.pr(),w.detail(),null,null);
            require(!"MERGED".equals(w.phase()),"Нет подтверждения ранее обнаруженного слияния.");
            checkBase(w);
            run=latest(p,runs(p));
            if (run==null || !"completed".equals(run.status())) {
                require(w.published()!=null && w.published().plus(Duration.ofHours(2)).isAfter(Instant.now()),
                        "Нет полного результата CI за два часа.");
                return new Result("CI",p.number(),run==null?"Ожидаю запуск pr-checks.yml.":"GitHub Actions выполняет проверки.",run,null);
            }
            String root="/actions/runs/"+run.id();
            if (!"success".equals(run.conclusion())) {
                String failure=failedChecks(p,run,root);
                if (w.target().number()==1) failure+=primaryCoverage(p,run,root);
                throw new Hold(failure);
            }
            jobs(p,run,api.get(w.repo(),root+"/attempts/"+run.attempt()+"/jobs?per_page=100"));
            var artifacts=api.get(w.repo(),root+"/artifacts?per_page=100");
            var decisions=api.reports(w.repo(),artifact(p,run,artifacts,"admission-"+run.attempt()),Set.of("admission.json"));
            require(decisions.containsKey("admission.json"),"Нет admission.json.");
            admission(p,run,decisions.get("admission.json"));
            var reports=api.reports(w.repo(),artifact(p,run,artifacts,"line-coverage"),Set.of("pr/merged.json","base/merged.json"));
            require(reports.containsKey("pr/merged.json"),"Нет отчёта покрытия PR.");
            var head=coverage(reports.get("pr/merged.json"),p.head());
            require(reports.containsKey("base/merged.json"),"Нет покрытия базы. PR "+head.label());
            String metrics=compare(head,coverage(reports.get("base/merged.json"),p.base()));
            require(!tree.changedChecks() && w.target().number()!=1 && !"G01".equals(w.issue().path("code").asText()),
                    "Первая поставка или изменение самих проверок требует решения владельца. "+metrics);
            require("clean".equals(pr.path("mergeable_state").asText()) && pr.path("mergeable").booleanValue(),
                    "GitHub не подтверждает возможность чистого слияния. "+metrics);
            var commit="/commits/"+p.head();
            allChecks(p,api.get(w.repo(),commit+"/check-runs?filter=latest&per_page=100"),
                    api.get(w.repo(),commit+"/status?per_page=100"));
            if (!autoMerge) return new Result("GREEN",p.number(),"Проверки пройдены, автослияние выключено. "+metrics,run,null);

            // Never authorize from a previous poll. A new attempt, a changed PR or a revoked decision invalidates the result.
            checkIssue(w);
            require(run.equals(latest(p,runs(p))),"Запуск CI изменился во время проверки.");
            var current=readPull(w,p);
            pull(p,current);
            require(!current.path("merged").asBoolean() && current.path("mergeable").booleanValue()
                    && "clean".equals(current.path("mergeable_state").asText()),"Статус слияния изменился.");
            checkBase(w);
            git.requireTip(w.target());
            guard.beforeWrite(true);
            api.merge(p);
            return new Result("MERGING",w.pr(),"Запрос слияния отправлен. Сверяю результат. "+metrics,run,null);
        } catch (Hold reason) {
            return new Result(w.pr()==0?"BLOCKED":"OWNER",w.pr(),reason.getMessage(),run,null);
        }
    }

    private String failedChecks(Pull p,Run run,String root) {
        var failed=new java.util.TreeSet<String>();
        try {
            var response=api.get(p.repo(),root+"/attempts/"+run.attempt()+"/jobs?per_page=100");
            if(response!=null) for (var job : list(response,"jobs")) {
                String name=job.path("name").asText();
                if (JOBS.containsValue(name) && number(job.path("run_id"),run.id())
                        && number(job.path("run_attempt"),run.attempt()) && p.head().equals(job.path("head_sha").asText())
                        && !"success".equals(job.path("conclusion").asText())) failed.add(name);
            }
        } catch (Hold|DeliveryGitHub.Unavailable unavailable) {
            return "CI не пройден. Список заданий недоступен.";
        }
        return failed.isEmpty() ? "CI не пройден." : "Не прошли проверки · "+String.join(", ",failed)+".";
    }

    private String primaryCoverage(Pull p,Run run,String root) {
        try {
            var artifacts=api.get(p.repo(),root+"/artifacts?per_page=100");
            var reports=api.reports(p.repo(),artifact(p,run,artifacts,"line-coverage"),
                    Set.of("pr/merged.json","base/merged.json","merged.json"));
            var report=reports.getOrDefault("pr/merged.json",reports.get("merged.json"));
            if (report!=null) return " Первичное покрытие PR "+coverage(report,p.head()).label()
                    +". Отчёт line-coverage в GitHub Actions. Требуется решение владельца.";
        } catch (Hold|DeliveryGitHub.Unavailable unavailable) {
            // The run has already failed. Optional diagnostic data must never undo that decision.
        }
        return " Первичный отчёт покрытия не подтверждён. Проверьте line-coverage в GitHub Actions.";
    }

    private Result publish(Work w,Guard guard) {
        checkBase(w);
        checkIssue(w);
        var existing=api.get(w.repo(),"/pulls?state=all&head="+w.repo().split("/")[0]+"%3A"+w.target().branch()+"&per_page=100");
        require(existing.isArray() && existing.size()<=1,"Неоднозначная история PR этой ветки.");
        JsonNode pr;
        if(existing.isEmpty()) {
            guard.beforeWrite(false);
            api.publish(git,w.target(),w.repo());
            checkBase(w);
            git.requireTip(w.target());
            guard.beforeWrite(false);
            pr=api.create(w.repo(),w.target(),w.issue().path("criteria").size());
        } else pr=existing.get(0);
        require(pr.path("number").isInt() && pr.path("number").intValue()>0
                && pr.path("body").asText().startsWith(DeliveryGitHub.marker(w.target())),"Не удалось подтвердить принадлежность PR.");
        var p=w.pull(pr.path("number").intValue());
        pull(p,pr);
        return new Result("CI",p.number(),"PR опубликован. Ожидаю GitHub Actions.",null,null);
    }

    private JsonNode readPull(Work w,Pull p) {
        var pr=api.get(p.repo(),"/pulls/"+p.number());
        require(pr.path("body").asText().startsWith(DeliveryGitHub.marker(w.target())),"Метка PR изменилась.");
        return pr;
    }

    private JsonNode runs(Pull p) {
        return api.get(p.repo(),"/actions/runs?event=pull_request&head_sha="+p.head()+"&per_page=100");
    }

    private void checkBase(Work w) {
        var base=api.get(w.repo(),"/branches/main");
        require(w.target().base().equals(base.at("/commit/sha").asText()),"Изменился main. Нужна проверка на новой базе.");
    }

    private void checkIssue(Work w) {
        var issue=api.get(w.repo(),"/issues/"+w.target().number());
        require(number(issue.path("id"),w.issueId()) && "open".equals(issue.path("state").asText())
                && !issue.has("pull_request") && w.issue().path("title").asText().equals(issue.path("title").asText())
                && w.issue().path("body").asText().equals(issue.path("body").asText("").replace("\r\n","\n")),
                "Изменились требования или статус Issue.");
    }

    private Result confirmed(Work w,JsonNode pr,DevelopmentGit.DeliveryTree tree) {
        pull(w.pull(w.pr()),pr);
        String sha=pr.path("merge_commit_sha").asText();
        require(sha.matches("[a-f0-9]{40}") && "closed".equals(pr.path("state").asText()),"Слияние не подтверждено.");
        var commit=api.get(w.repo(),"/git/commits/"+sha);
        var parents=commit.path("parents");
        require(sha.equals(commit.path("sha").asText()) && tree.tree().equals(commit.at("/tree/sha").asText())
                && parents.isArray() && (parents.size()==1 || parents.size()==2)
                && w.target().base().equals(commit.at("/parents/0/sha").asText())
                && (parents.size()==1 || w.target().parent().equals(commit.at("/parents/1/sha").asText())),
                "Слитое дерево или родители не совпадают с проверенной версией.");
        var compare=api.get(w.repo(),"/compare/"+sha+"...main?per_page=1");
        require(sha.equals(compare.at("/merge_base_commit/sha").asText()),"Коммит не подтверждён в main.");
        return new Result("MERGED",w.pr(),"Слияние подтверждено. Жду закрытия Issue и синхронизации.",null,sha);
    }
}
