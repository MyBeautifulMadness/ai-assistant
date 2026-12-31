package com.aiassistant.project;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.springframework.context.support.GenericApplicationContext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

public class DevelopmentFixture {
    private final Path source;
    private final Path work;
    private final String base;

    public DevelopmentFixture(Path root) throws Exception {
        source = root.resolve("origin");
        work = root.resolve("branches");
        try (var git = Git.init().setInitialBranch("main").setDirectory(source.toFile()).call()) {
            Files.writeString(source.resolve("README.md"),"Isolated fixture\n");
            Files.writeString(source.resolve(".env"),"PRIVATE_FIXTURE_DO_NOT_SEND");
            Files.createDirectories(source.resolve("tools"));
            // Either file fits by itself. The second requires a targeted request after the first prompt.
            Files.writeString(source.resolve("tools/aaa.md"),"a".repeat(30000));
            Files.writeString(source.resolve("tools/zzz.md"),"z".repeat(30000));
            git.add().addFilepattern(".").call();
            base = git.commit().setAuthor("Test","test@localhost").setCommitter("Test","test@localhost")
                    .setMessage("Fixture").call().name();
        }
    }

    public String base() { return base; }

    public void verifyDelivery(org.springframework.context.ApplicationContext app) {
        var db=app.getBean(org.springframework.jdbc.core.JdbcTemplate.class);
        var tx=new org.springframework.transaction.support.TransactionTemplate(
                app.getBean(org.springframework.transaction.PlatformTransactionManager.class));
        var window=app.getBean(ProjectWindow.class);
        var api=mock(DeliveryGitHub.class);
        var flow=mock(PullRequestFlow.class);
        when(api.configured()).thenReturn(true);
        var delivery=new ProjectDelivery(db,new ObjectMapper(),window,api,flow,true,true,true);
        when(flow.poll(any(),eq(true),any())).thenAnswer(call->{
            PullRequestFlow.Work w=call.getArgument(0);
            PullRequestFlow.Guard guard=call.getArgument(2);
            if(w.pr()==0) {
                guard.beforeWrite(false);
                return new PullRequestFlow.Result("CI",17,"Waiting",null,null);
            }
            return new PullRequestFlow.Result("MERGED",17,"Merged",null,"d".repeat(40));
        });
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            assertThat(db.queryForObject("SELECT count(*) FROM project_reviewed_code",Integer.class)).isOne();
            db.update("UPDATE github_projects SET paused=true");
            delivery.tick();
            verifyNoInteractions(flow);
            db.update("UPDATE github_projects SET paused=false");
            delivery.tick();
            assertThat(delivery.show(window.owner(),window.repository(),1)).contains("CI","team/game/pull/17");
            delivery.tick();
            org.mockito.Mockito.verify(flow,times(1)).poll(any(),anyBoolean(),any());
            db.update("UPDATE project_pull_requests SET next_poll=now()");
            delivery.tick();
            assertThat(db.queryForObject("SELECT count(*) FROM project_deliveries",Integer.class)).isZero();
            db.update("""
                    INSERT INTO project_issue_versions(project_id,number,revision,content)
                    SELECT project_id,number,revision+1,content||'{"state":"closed","stateReason":"completed"}'::jsonb
                    FROM project_backlog WHERE number=1
                    """);
            db.update("UPDATE project_issues SET revision=revision+1 WHERE number=1");
            var review=db.queryForObject("SELECT review_id FROM project_pull_requests",java.util.UUID.class);
            delivery.confirm(review);
            delivery.confirm(review);
            assertThat(db.queryForObject("SELECT count(*) FROM project_deliveries",Integer.class)).isOne();
            assertThat(db.queryForObject("SELECT stage FROM project_pipeline",String.class)).isEqualTo("DONE");
        });
        delivery.stop();
    }

    public void verifyReviewTransitions(org.springframework.context.ApplicationContext app) {
        var db=app.getBean(org.springframework.jdbc.core.JdbcTemplate.class);
        var scheduler=app.getBean(ProjectScheduler.class);
        var tx=new org.springframework.transaction.support.TransactionTemplate(
                app.getBean(org.springframework.transaction.PlatformTransactionManager.class));
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            var id=db.queryForObject("SELECT task_id FROM project_code_reviews WHERE verdict='APPROVED'",java.util.UUID.class);
            db.update("UPDATE project_code_reviews SET verdict='MORE',part_count=2 WHERE task_id=?",id);
            var next=scheduler.next();
            assertThat(next.stage()).isEqualTo("REVIEW");
            assertThat(next.codePart()).isEqualTo(2);
            assertThat(next.codeRound()).isOne();
            assertThat(next.codeStep()).isEqualTo(db.queryForObject(
                    "SELECT code_step FROM project_task_links WHERE task_id=?",java.util.UUID.class,id));
            db.update("UPDATE github_projects SET paused=true");
            assertThat(scheduler.next()).isNull();
            db.update("UPDATE github_projects SET paused=false");
            db.update("UPDATE project_code_reviews SET verdict='OWNER',part_count=1 WHERE task_id=?",id);
            assertThat(scheduler.next()).isNull();
            assertThat(db.queryForObject("SELECT stage FROM project_pipeline",String.class)).isEqualTo("CODE_BLOCKED");
            db.update("UPDATE project_code_reviews SET verdict='CHANGES' WHERE task_id=?",id);
            assertThat(scheduler.next().codeRound()).isEqualTo(2);
            db.update("UPDATE project_task_links SET code_round=2 WHERE task_id=?",id);
            assertThat(scheduler.next()).isNull();
            assertThat(db.queryForObject("SELECT stage FROM project_pipeline",String.class)).isEqualTo("CODE_BLOCKED");
        });
    }

    public void verifyRecheck(org.springframework.context.ApplicationContext app) {
        var db=app.getBean(org.springframework.jdbc.core.JdbcTemplate.class);
        var developer=app.getBean(ProjectDeveloper.class);
        var tx=new org.springframework.transaction.support.TransactionTemplate(
                app.getBean(org.springframework.transaction.PlatformTransactionManager.class));
        for (boolean pass : new boolean[]{true,false}) tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            assertThat(developer.pendingCoverage()).isNull();
            db.update("""
                    UPDATE project_development_steps SET check_version=0,files='["scripts/collect-coverage.py"]'
                    WHERE outcome='PASSED'
                    """);
            var pending=developer.pendingCoverage();
            assertThat(pending).isNotNull();
            assertThat(pending.repairs()).isOne();
            var verification=new ProjectDeveloper.Verification("sha256:"+"a".repeat(64),
                    new com.aiassistant.sandbox.DevelopmentSandbox.Result(pass,pass ? "ok" : "COVERAGE: 11/51"));
            db.update("UPDATE github_projects SET paused=true");
            developer.saveCoverage(pending,verification);
            assertThat(db.queryForObject("SELECT count(*) FROM project_final_rechecks",Integer.class)).isZero();
            db.update("UPDATE github_projects SET paused=false");
            developer.saveCoverage(pending,verification);
            developer.saveCoverage(pending,verification);
            assertThat(developer.pendingCoverage()).isNull();
            assertThat(db.queryForObject("SELECT previous_checks FROM project_final_rechecks",String.class)).contains("xUnit");
            assertThat(db.queryForObject("SELECT stage FROM project_pipeline",String.class))
                    .isEqualTo(pass ? "REVIEW" : "DEVELOPMENT");
            if (!pass) {
                assertThat(db.queryForObject("SELECT repair_number FROM project_pipeline q JOIN project_development_positions pos "
                        + "ON pos.dev_review=q.feedback_id AND pos.turn=q.dev_turn WHERE q.status IS NULL",Integer.class)).isEqualTo(2);
                assertThat(ProjectDeveloper.finalVerdict(verification.result(),2)).isEqualTo("BLOCKED");
            }
        });
    }

    public void install(GenericApplicationContext beans) {
        beans.registerBean("fixtureGit",DevelopmentGit.class, () -> new DevelopmentGit(work.toString()) {
            @Override String origin(String repository) {
                assertThat(repository).isEqualTo("team/game");
                return source.toUri().toString();
            }
        }, bd -> bd.setPrimary(true));
    }

    public void verify(String commit, String branch) throws Exception {
        try (var original = Git.open(source.toFile()); var dirs = Files.list(work);
             var git = Git.open(dirs.findFirst().orElseThrow().toFile())) {
            assertThat(original.getRepository().resolve("HEAD").name()).isEqualTo(base);
            assertThat(original.status().call().isClean()).isTrue();
            assertThat(git.getRepository().resolve("refs/heads/" + branch).name()).isEqualTo(commit);
            assertThat(git.log().add(ObjectId.fromString(commit)).call()).hasSize(6);
            assertThat(git.getRepository().isBare()).isTrue();
            assertThat(git.remoteList().call()).isEmpty();
        }
    }

    public String answer(int turn) throws Exception {
        var json = new ObjectMapper();
        var result = json.createObjectNode().put("summary", "Шаг реализации " + turn).putNull("blocked");
        var files = result.putArray("files");
        Map<String,String> contents = switch (turn) {
            case 1 -> Map.of(
                "game/Rules/Rules.csproj","""
                        <Project Sdk="Microsoft.NET.Sdk">
                          <PropertyGroup><TargetFramework>net10.0</TargetFramework></PropertyGroup>
                        </Project>
                        """,
                "game/Rules/Rules.cs","public static class Rules { public static int Value => 41; }");
            case 2 -> Map.of(
                "tests/Rules/Tests.csproj","""
                        <Project Sdk="Microsoft.NET.Sdk">
                          <PropertyGroup><TargetFramework>net10.0</TargetFramework></PropertyGroup>
                          <ItemGroup>
                            <ProjectReference Include="../../game/Rules/Rules.csproj" />
                            <PackageReference Include="Microsoft.NET.Test.Sdk" Version="17.14.1"/>
                            <PackageReference Include="xunit" Version="2.9.3"/>
                            <PackageReference Include="xunit.runner.visualstudio" Version="3.1.4"/>
                          </ItemGroup>
                        </Project>
                        """,
                "tests/Rules/Tests.cs","public class Tests { [Xunit.Fact] public void VerifyValue() => Xunit.Assert.Equal(42, Rules.Value); }",
                "game/Client/Client.csproj","""
                        <Project Sdk="Godot.NET.Sdk/4.8.0">
                          <PropertyGroup><TargetFramework>net10.0</TargetFramework><EnableDynamicLoading>true</EnableDynamicLoading></PropertyGroup>
                          <ItemGroup><ProjectReference Include="../Rules/Rules.csproj" /></ItemGroup>
                        </Project>
                        """,
                "game/Client/project.godot","""
                        config_version=5
                        [application]
                        config/name="Client"
                        run/main_scene="res://Main.tscn"
                        [dotnet]
                        project/assembly_name="Client"
                        """,
                "game/Client/Main.tscn","""
                        [gd_scene load_steps=2 format=3]
                        [ext_resource type="Script" path="res://Main.cs" id="1"]
                        [node name="Test" type="Node"]
                        script = ExtResource("1")
                        """,
                "game/Client/Main.cs","""
                        using Godot;
                        public partial class Main : Node {
                            public override void _Ready() {
                                GD.Print("Scene value = " + Rules.Value);
                                GetTree().Quit(Rules.Value == 42 ? 0 : 7);
                            }
                        }
                        """);
            case 3 -> Map.of("game/Rules/Rules.cs","public static class Rules { public static int Value => 42; }");
            default -> throw new AssertionError();
        };
        contents.forEach((path,content) -> files.addObject().put("path",path).put("content",content));
        return result.toString();
    }
}
