package com.aiassistant.project;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static com.aiassistant.project.QualityGate.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class QualityGateTest {
    private final ObjectMapper json=new ObjectMapper();
    private final String base="a".repeat(40),head="b".repeat(40),repo="org/game";
    private final DevelopmentGit.Target target=new DevelopmentGit.Target(UUID.randomUUID(),2,1,1,base,head);
    private final DeliveryGitHub api=mock(DeliveryGitHub.class);
    private final DevelopmentGit git=mock(DevelopmentGit.class);
    private final PullRequestFlow flow=new PullRequestFlow(api,git);
    private final PullRequestFlow.Guard guard=mock(PullRequestFlow.Guard.class);
    private final PullRequestFlow.Work w=new PullRequestFlow.Work(UUID.randomUUID(),UUID.randomUUID(),repo,42,18,
            json.createObjectNode().put("title","Game").put("body","Build"),target,8,"CI","",Instant.now());
    private final ObjectNode pr=json.createObjectNode().put("number",8).put("state","open").put("draft",false)
            .put("body",DeliveryGitHub.marker(target)).put("mergeable",true).put("mergeable_state","clean").put("merged",false);
    private final ObjectNode runs=json.createObjectNode().put("total_count",1);
    private final ObjectNode run=runs.putArray("workflow_runs").addObject();
    private final ObjectNode jobs=json.createObjectNode().put("total_count",10);
    private final ObjectNode artifacts=json.createObjectNode().put("total_count",2);
    private final ObjectNode admission=json.createObjectNode().put("schema_version",1).put("pull_request",8)
            .put("admitted",true).put("run_attempt",2).put("run_id",701).put("base_branch","main")
            .put("repository",repo).put("base_sha",base).put("head_sha",head);
    private final String runPath="/actions/runs/701";

    @BeforeEach void fixture() {
        var meta=json.createObjectNode().put("id",42).put("full_name",repo).put("default_branch","main");
        pr.putObject("head").put("sha",head).put("ref",target.branch()).set("repo",meta);
        pr.putObject("base").put("sha",base).put("ref","main").set("repo",meta);
        when(api.get(repo,"")).thenReturn(meta);
        when(api.get(repo,"/branches/main")).thenReturn(json.createObjectNode().set("commit",pr.path("base")));
        when(api.get(repo,"/pulls/8")).thenReturn(pr);
        when(api.get(repo,"/issues/2")).thenReturn(json.createObjectNode().put("id",18).put("state","open")
                .put("title","Game").put("body","Build"));
        when(git.inspect(target)).thenReturn(new DevelopmentGit.DeliveryTree("e".repeat(40),false));
        run.put("id",701).put("event","pull_request").put("path",WORKFLOW).put("head_sha",head)
                .put("head_branch",target.branch()).put("run_attempt",2).put("run_number",5)
                .put("status","completed").put("conclusion","success").put("run_started_at","2026-01-01T10:00:00Z");
        run.set("repository",meta);
        run.set("head_repository",meta);
        run.putArray("pull_requests").add(pr.deepCopy());
        when(api.get(repo,"/actions/runs?event=pull_request&head_sha="+head+"&per_page=100")).thenReturn(runs);
        var list=jobs.putArray("jobs");
        var checks=admission.putObject("checks");
        admission.putArray("reasons");
        JOBS.forEach((key,name)->{
            list.addObject().put("name",name).put("run_attempt",2).put("run_id",701).put("head_sha",head)
                    .put("status","completed").put("conclusion","success");
            if (!key.equals("admission")) checks.put(key,"success");
        });
        when(api.get(repo,runPath+"/attempts/2/jobs?per_page=100")).thenReturn(jobs);
        var checkRuns=json.createObjectNode().put("total_count",10);
        var all=checkRuns.putArray("check_runs");
        JOBS.values().forEach(name->all.addObject().put("name",name).put("status","completed")
                .put("head_sha",head).put("conclusion","success").putObject("app").put("slug","github-actions"));
        when(api.get(repo,"/commits/"+head+"/check-runs?filter=latest&per_page=100")).thenReturn(checkRuns);
        var status=json.createObjectNode().put("total_count",0).put("sha",head);
        status.putArray("statuses");
        when(api.get(repo,"/commits/"+head+"/status?per_page=100")).thenReturn(status);
        var entries=artifacts.putArray("artifacts");
        for (String name : Set.of("line-coverage","admission-2")) {
            var a=entries.addObject().put("id",entries.size()+1).put("name",name).put("expired",false)
                    .put("created_at","2026-01-01T10:02:00Z");
            a.putObject("workflow_run").put("head_sha",head).put("id",701).put("repository_id",42);
            if(name.equals("admission-2")) when(api.reports(repo,a,Set.of("admission.json")))
                    .thenReturn(Map.of("admission.json",admission));
            else when(api.reports(repo,a,Set.of("pr/merged.json","base/merged.json")))
                    .thenReturn(Map.of("pr/merged.json",report(head,80),"base/merged.json",report(base,79)));
        }
        when(api.get(repo,runPath+"/artifacts?per_page=100")).thenReturn(artifacts);
    }

    private ObjectNode report(String sha,int covered) {
        var root=json.createObjectNode().put("sha",sha).put("covered",covered).put("total",100);
        var files=root.putArray("files");
        for(String module : new String[]{"Rules","Client"}) {
            var lines=files.addObject().put("path","game/"+module+"/File.cs").putArray("lines");
            for(int i=1;i<=50;i++) lines.addObject().put("number",i).put("covered",i<=covered);
            covered-=50;
        }
        return root;
    }

    @Test void greenBindsWritesToOneReviewedShaAndAllowsDryRun() {
        assertThat(flow.poll(w,false,guard).phase()).isEqualTo("GREEN");
        verify(api,never()).merge(any());
        var result=flow.poll(w,true,guard);
        assertThat(result.phase()).as(result.detail()).isEqualTo("MERGING");
        assertThat(result.detail()).contains("80/100","79/100");
        verify(guard).beforeWrite(true);
        verify(api).merge(w.pull(8));
    }

    private void denied() {
        assertThat(flow.poll(w,true,guard).phase()).isEqualTo("OWNER");
        verify(api,never()).merge(any());
    }

    @Test void blocksEverySkippedOrFailedJobAndPartialAttempt() {
        for(var item:jobs.path("jobs")) {
            var job=(ObjectNode)item;
            for(var state:Set.of("failure","skipped","cancelled","neutral")) {
                job.put("conclusion",state);
                denied();
            }
            job.put("conclusion","success").put("run_attempt",1);
            denied();
            job.put("run_attempt",2);
        }
        jobs.put("total_count",11);
        denied();
    }

    @Test void coverageCannotBeRoundedForgedOrLimitedToRules() {
        assertThat(compare(coverage(report(head,70),head),coverage(report(base,70),base))).contains("70/100");
        assertThatThrownBy(()->compare(new Coverage(79,100),new Coverage(80,100))).isInstanceOf(Hold.class);
        assertThatThrownBy(()->compare(new Coverage(69999,100000),new Coverage(1,2))).isInstanceOf(Hold.class);
        var partial=report(head,100);
        partial.withArray("files").remove(1);
        partial.put("covered",50).put("total",50);
        assertThatThrownBy(()->coverage(partial,head)).isInstanceOf(Hold.class);
        assertThatThrownBy(()->coverage(report(head,79).put("covered",80),head)).isInstanceOf(Hold.class);
        assertThatThrownBy(()->coverage(report(head,80),base)).isInstanceOf(Hold.class);
    }

    @Test void noGreenFromEditedReportsOrNewerFailedRuns() {
        admission.put("base_sha",head);
        denied();
        admission.put("base_sha",base).put("run_attempt",1);
        denied();
        admission.put("run_attempt",2).put("admitted",false);
        denied();
        admission.put("admitted",true);
        ((ObjectNode)admission.path("checks")).remove("gitleaks");
        denied();
        ((ObjectNode)admission.path("checks")).put("gitleaks","success");
        runs.put("total_count",2);
        runs.withArray("workflow_runs").add(run.deepCopy().put("id",702).put("run_number",6).put("conclusion","failure"));
        denied();
    }

    @Test void pausesForMissingOrStaleEvidenceAndChangedChecks() {
        var a=(ObjectNode)artifacts.at("/artifacts/0");
        a.put("expired",true);
        denied();
        a.put("expired",false).put("created_at","2025-01-01T10:00:00Z");
        denied();
        a.put("created_at","2026-01-01T10:02:00Z");
        when(git.inspect(target)).thenReturn(new DevelopmentGit.DeliveryTree("e".repeat(40),true));
        denied();
    }

    @Test void cannotMergeWhenHeadChangesDuringValidationOrOwnerPaused() {
        var changed=pr.deepCopy();
        ((ObjectNode)changed.path("head")).put("sha","f".repeat(40));
        when(api.get(repo,"/pulls/8")).thenReturn(pr,changed);
        denied();
        when(api.get(repo,"/pulls/8")).thenReturn(pr);
        doThrow(new DeliveryGitHub.Unavailable()).when(guard).beforeWrite(true);
        assertThatThrownBy(()->flow.poll(w,true,guard)).isInstanceOf(DeliveryGitHub.Unavailable.class);
        verify(api,never()).merge(any());
    }

    @Test void unrelatedFailedCheckAlsoBlocksAndUncertainMergeIsNeverReplayed() {
        var pending=new PullRequestFlow.Work(w.review(),w.lease(),repo,42,18,w.issue(),target,8,"MERGING","unknown",Instant.now());
        assertThat(flow.poll(pending,true,guard).phase()).isEqualTo("OWNER");
        String path="/commits/"+head+"/check-runs?filter=latest&per_page=100";
        var checks=(ObjectNode)api.get(repo,path);
        checks.put("total_count",11).withArray("check_runs").addObject().put("head_sha",head)
                .put("status","completed").put("conclusion","failure");
        denied();
    }

    @Test void initialDeliveryShowsCoverageToOwnerAndNeverMerges() {
        var first=new DevelopmentGit.Target(UUID.randomUUID(),1,1,1,base,head);
        var work=new PullRequestFlow.Work(w.review(),w.lease(),repo,42,18,w.issue(),first,8,"CI","",Instant.now());
        when(git.inspect(first)).thenReturn(new DevelopmentGit.DeliveryTree("e".repeat(40),true));
        pr.put("body",DeliveryGitHub.marker(first));
        ((ObjectNode)pr.path("head")).put("ref",first.branch());
        run.put("head_branch",first.branch()).put("conclusion","failure");
        var failure=(ObjectNode)jobs.at("/jobs/0");
        failure.put("conclusion","failure");
        when(api.reports(eq(repo),any(),eq(Set.of("pr/merged.json","base/merged.json","merged.json"))))
                .thenReturn(Map.of("pr/merged.json",report(head,91)));
        var result=flow.poll(work,true,guard);
        assertThat(result.phase()).isEqualTo("OWNER");
        assertThat(result.detail()).contains("91/100","line-coverage",failure.path("name").asText());
        failure.put("conclusion","success");
        run.put("conclusion","success");
        assertThat(flow.poll(work,true,guard).phase()).isEqualTo("OWNER");
        verify(api,never()).merge(any());
    }

    @Test void cannotUseUnrelatedOrPartialRun() {
        run.put("status","in_progress");
        assertThat(flow.poll(w,true,guard).phase()).isEqualTo("CI");
        run.put("status","completed");
        ((ObjectNode)run.at("/pull_requests/0")).put("number",9);
        denied();
    }

    @Test void recoversPublishedRequestAndNeverReplacesForeignOne() {
        var initial=new PullRequestFlow.Work(w.review(),w.lease(),repo,42,18,w.issue(),target,0,"PUBLISH","",null);
        var path="/pulls?state=all&head=org%3A"+target.branch()+"&per_page=100";
        var existing=json.createArrayNode().add(pr);
        when(api.get(repo,path)).thenReturn(json.createArrayNode(),existing);
        when(api.create(repo,target,0)).thenReturn(pr);
        assertThat(flow.poll(initial,true,guard).pr()).isEqualTo(8);
        assertThat(flow.poll(initial,true,guard).pr()).isEqualTo(8);
        verify(api).publish(git,target,repo);
        verify(api).create(repo,target,0);
        pr.put("body","unrelated");
        assertThat(flow.poll(initial,true,guard).phase()).isEqualTo("BLOCKED");
    }

    @Test void verifiesRemoteMergeTreeAndAncestry() {
        var sha="d".repeat(40);
        pr.put("state","closed").put("merged",true).put("merge_commit_sha",sha);
        var commit=json.createObjectNode().put("sha",sha);
        commit.putObject("tree").put("sha","e".repeat(40));
        commit.putArray("parents").addObject().put("sha",base);
        when(api.get(repo,"/git/commits/"+sha)).thenReturn(commit);
        var compare=json.createObjectNode();
        compare.putObject("merge_base_commit").put("sha",sha);
        when(api.get(repo,"/compare/"+sha+"...main?per_page=1")).thenReturn(compare);
        assertThat(flow.poll(w,true,guard).phase()).isEqualTo("MERGED");
        commit.putObject("tree").put("sha",base);
        denied();
    }

    @Test void zipReportsAreBoundedStrictAndNeverExtractedToDisk() throws Exception {
        var client=new DeliveryGitHub(json,"fixture");
        var buffer=new ByteArrayOutputStream();
        try(var zip=new ZipOutputStream(buffer)) {
            zip.putNextEntry(new ZipEntry("admission.json"));
            zip.write(json.writeValueAsBytes(admission));
        }
        var bytes=buffer.toByteArray();
        String digest="sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        assertThat(client.unpack(bytes,digest,Set.of("admission.json"))).containsKey("admission.json");
        assertThatThrownBy(()->client.unpack(bytes,"sha256:bad",Set.of("admission.json"))).isInstanceOf(Hold.class);
        assertThatThrownBy(()->client.unpack(bytes,digest,Set.of("other.json"))).isInstanceOf(Hold.class);
        assertThat(DeliveryGitHub.allowedDownload(URI.create("https://a.blob.core.windows.net/zip"))).isTrue();
        assertThat(DeliveryGitHub.allowedDownload(URI.create("https://evil.example/zip"))).isFalse();
    }
}
