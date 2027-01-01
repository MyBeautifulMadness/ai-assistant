package com.aiassistant.project;

import com.aiassistant.config.OwnerIdentity;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.ChatRequest;
import com.aiassistant.contracts.llm.ChatResponse;
import com.aiassistant.contracts.llm.FinishReason;
import com.aiassistant.contracts.llm.LlmClient;
import com.aiassistant.contracts.llm.Message;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.contracts.task.TaskService;
import com.aiassistant.contracts.task.TaskView;
import com.aiassistant.host.HostRecovery;
import com.aiassistant.host.HostSchedule;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.PageRequest;
import com.aiassistant.integrations.PublicApiHttp;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "PROJECT_TEST_DB_URL", matches = "jdbc:postgresql:.+")
class ProjectStoreTest {
    private static final String REPO = "team/game";
    private final String schema = "backlog_" + UUID.randomUUID().toString().replace("-", "");
    private final ObjectMapper json = new ObjectMapper();
    private final UUID owner = UUID.randomUUID();
    private final GitHubIssues github = mock(GitHubIssues.class);
    private final OwnerIdentity identity = mock(OwnerIdentity.class);
    private JdbcTemplate db;
    private JdbcTemplate admin;
    private ProjectStore store;
    private ProjectService project;
    private ProjectCommands commands;
    private ProjectScheduler scheduler;
    private ProjectQuestions questions;
    private final ProjectAdmission admission = mock(ProjectAdmission.class);
    private final TaskService tasks = mock(TaskService.class);
    private final HostRecovery recovery = mock(HostRecovery.class);

    @BeforeEach
    void prepare() {
        var url = System.getenv("PROJECT_TEST_DB_URL");
        var password = System.getenv("PROJECT_TEST_DB_PASSWORD");
        admin = new JdbcTemplate(new DriverManagerDataSource(url, "postgres", password));
        admin.execute("CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public");
        admin.execute("CREATE SCHEMA " + schema);
        var source = new DriverManagerDataSource(url + "?currentSchema=" + schema + ",public", "postgres", password);
        Flyway.configure().dataSource(source).defaultSchema(schema).load().migrate();
        db = new JdbcTemplate(source);
        db.update("INSERT INTO owners(id) VALUES (?)", owner);
        store = new ProjectStore(db, new DataSourceTransactionManager(source), json);
        when(identity.configuredOwner()).thenReturn(Optional.of(owner));
        project = new ProjectService(identity, github, store, REPO, Duration.ofMinutes(15));
        configure(false);
    }

    private ProjectWindow window;
    private void configure(boolean enabled) {
        configure(enabled,null);
    }

    private void configure(boolean enabled,DevelopmentGit git) {
        if (scheduler!=null) scheduler.stop();
        var tx = new DataSourceTransactionManager(db.getDataSource());
        var hours = new HostSchedule("UTC", "00:00", "00:00", Duration.ZERO);
        when(recovery.backgroundReady(any())).thenReturn(true);
        when(recovery.status()).thenReturn(mock(HostRecovery.Report.class));
        window = new ProjectWindow(identity, hours, recovery, REPO, Duration.ofMinutes(15), true, git!=null, false, enabled, Duration.ofMinutes(5));
        var developer=git==null ? mock(ProjectDeveloper.class) : new ProjectDeveloper(db,admission,window,git,
                mock(com.aiassistant.sandbox.DevelopmentSandbox.class),github,json,mock(LlmClient.class),"sol",32768,126000);
        var controls = new ProjectControls(db, tx, window, json, tasks,developer);
        ideas = new ProjectIdeas(db, tx, window, project, controls, json, writer);
        scheduler = new ProjectScheduler(db, tx, window, identity, tasks, admission, developer, ideas, "Asia/Tomsk", true, "", "");
        questions = new ProjectQuestions(db, json, tx, window, "Asia/Tomsk", "18:00", "22:00", true);
        commands = new ProjectCommands(project, controls, new ProjectProgress(project, scheduler, db, json),
                questions, mock(ProjectDevlog.class), mock(ProjectDelivery.class), ideas, "Asia/Tomsk");
    }

    private ProjectIdeas ideas;
    private final DeliveryGitHub writer=mock(DeliveryGitHub.class);

    @AfterEach
    void clean() {
        if (scheduler != null) scheduler.stop();
        if (project != null) project.stop();
        admin.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }

    private GitHubIssues.Issue issue(int n, String body, int... dependencies) {
        var data = json.createObjectNode().put("title", "Test").put("body", body).put("state", "open");
        data.putArray("labels").add("status:approved");
        data.putArray("criteria").addObject().put("checked", false).put("text", body);
        data.set("blockedBy", json.valueToTree(dependencies));
        return new GitHubIssues.Issue(n, 8300000000L + n, Instant.parse("2026-12-27T01:02:03Z"), data);
    }

    private GitHubIssues.Snapshot snapshot(GitHubIssues.Issue... issues) {
        return new GitHubIssues.Snapshot(7000000000L, List.of(issues));
    }

    private static final BacklogIdea IDEA=new BacklogIdea("Сравнение маршрутов бойца",
            "До хода можно сравнить две доступные клетки.",
            List.of("Доступная клетка показывает цену шага.","За край поля маршрут не строится."),
            List.of(1),"docs/GDD.md","Подходит для наглядной проверки расхода действий.",2);

    private void stageIdea() {
        configure(true);
        when(writer.configured()).thenReturn(true);
        when(github.read(REPO)).thenReturn(snapshot(issue(1,"first")));
        project.sync(owner);
        UUID workspace=UUID.randomUUID();
        when(identity.workspaceFor(owner)).thenReturn(Optional.of(workspace));
        db.update("INSERT INTO workspaces(id,owner_id,label) VALUES (?,?,'test')",workspace,owner);
        when(admission.check(ChatRequest.Purpose.BACKLOG)).thenReturn(new ProjectAdmission.Decision(true,"Sol"));
        when(tasks.submitBackground(eq(owner),any(),anyString(),anyString(),any())).thenAnswer(call->{
            UUID id=UUID.randomUUID();
            db.update("""
                    INSERT INTO tasks(id,owner_id,conversation_id,workspace_id,source,idempotency_key,text,trace_id)
                    VALUES (?,?,?,?,'BACKGROUND',?,?,repeat('a',32))
                    """,id,owner,call.getArgument(1),workspace,call.getArgument(3),call.getArgument(2));
            var job=mock(TaskView.class);
            when(job.getId()).thenReturn(id);
            return job;
        });
        commands.cli(owner,"/pause");
        scheduler.tick();
        verifyNoInteractions(tasks);
        commands.cli(owner,"/resume");
        scheduler.tick();
        scheduler.tick();
        verify(tasks,times(1)).submitBackground(eq(owner),any(),anyString(),anyString(),any());
        var task=db.queryForObject("SELECT task_id FROM project_idea_runs",UUID.class);
        var chat=db.queryForObject("SELECT conversation_id FROM tasks WHERE id=?",UUID.class,task);
        var ctx=new ExecutionContext(owner,chat,task,"a".repeat(32),workspace,"/workspace",Instant.now().plusSeconds(120)).asBackground();
        db.update("UPDATE tasks SET status='RUNNING',started_at=now(),deadline=now()+interval '2 minutes' WHERE id=?",task);
        var model=mock(LlmClient.class);
        var docs=mock(ProjectSources.class);
        var snapshot=json.createObjectNode().put("base","a".repeat(40));
        snapshot.putObject("documents").put("docs/GDD.md","Поле и движение");
        snapshot.putArray("codePaths").add("game/Rules/Unit.cs");
        when(docs.backlog(eq(REPO),eq(7000000000L),any())).thenReturn(snapshot);
        when(model.chat(any(),eq(ctx))).thenAnswer(call->{
            var request=call.getArgument(0,ChatRequest.class);
            assertThat(request.purpose()).isEqualTo(ChatRequest.Purpose.BACKLOG);
            assertThat(request.getTools()).isEmpty();
            assertThat(request.getMessages().getLast().getContent()).contains("Поле и движение","first","game/Rules/Unit.cs");
            db.update("INSERT INTO llm_budget_days(budget_day,limit_usd) VALUES (current_date,35)");
            String route=com.aiassistant.budget.PlanRouting.planningRoute(ChatRequest.Purpose.BACKLOG,true);
            db.update("""
                    INSERT INTO llm_budget_calls(id,budget_day,task_id,workload,model,operation,started_at,finished_at,
                        state,maximum_usd,cost_usd) VALUES (gen_random_uuid(),current_date,?,'BACKGROUND',?,'CHAT',
                        now(),now(),'SETTLED',1,0.01)
                    """,task,route);
            return new ChatResponse(new Message(Role.ASSISTANT,json.writeValueAsString(IDEA),List.of(),null),FinishReason.STOP,null,route);
        });
        var discovery=new BacklogDiscovery(db,json,window,admission,docs,model,"test",32768);
        discovery.finish(task,discovery.run(ctx));
        db.update("UPDATE tasks SET status='SUCCEEDED',finished_at=now(),answer='ok',iterations=1 WHERE id=?",task);
        assertThat(commands.cli(owner,"/ideas")).contains("Идея №1",IDEA.title());
        assertThat(commands.cli(owner,"/idea 1")).contains(IDEA.reason(),IDEA.body(),"Сложность");
        verify(writer,never()).createIssue(any(),any());
    }

    @Test
    void ideaRequiresSameChannelConfirmationThenExactGithubReceiptAndDependencies() throws Exception {
        stageIdea();
        var evening=Instant.now().atZone(java.time.ZoneId.of("Asia/Tomsk")).withHour(19).toInstant();
        db.update("UPDATE github_projects SET last_success_at=greatest(now(),?)",java.sql.Timestamp.from(evening));
        assertThat(questions.claim(owner,evening.minusSeconds(7200))).isNull();
        var notice=questions.claim(owner,evening);
        assertThat(notice.text()).contains("/idea 1");
        questions.sent(notice);
        assertThat(questions.claim(owner,evening.plusSeconds(180))).isNull();
        db.update("UPDATE github_projects SET last_success_at=now()");
        var confirmation=confirm("/accept 1");
        assertThat(commands.telegram(owner,confirmation,101)).contains("недействителен");
        assertThat(commands.cli(owner,confirmation)).contains("одобрена");
        var created=issue(14,IDEA.body(),1);
        created.content().put("title",IDEA.title()).putArray("labels");
        when(github.read(REPO)).thenReturn(snapshot(issue(1,"first")),snapshot(issue(1,"first"),created));
        when(writer.createIssue(REPO,IDEA)).thenReturn(json.createObjectNode().put("number",14)
                .put("id",created.id()).put("repository_url","https://api.github.com/repos/"+REPO)
                .put("title",IDEA.title()).put("body",IDEA.body()));
        ideas.publishOne();
        for (int i=0;i<100 && project.status(owner).approved()==0;i++) Thread.sleep(25);
        assertThat(project.issue(owner,14).decision()).isEqualTo("APPROVED");
        assertThat(commands.cli(owner,"/idea 1")).contains("/issue 14");
        db.update("UPDATE github_projects SET last_success_at=greatest(now(),?)",java.sql.Timestamp.from(evening));
        assertThat(questions.claim(owner,evening.plusSeconds(240)).text()).contains("Опубликовано","/issue 14");
        assertThat(scheduler.next()).isNull();
        ideas.publishOne();
        verify(writer,times(1)).createIssue(REPO,IDEA);
        verify(writer).addBlocker(REPO,14,8300000001L);
        created.content().put("title","Чужая редакция");
        project.sync(owner);
        assertThat(project.issue(owner,14).decision()).isEqualTo("PROPOSED");
    }

    @Test
    void delayedListingRetriesReadsOnlyAndLinksApprovedDraft() throws Exception {
        stageIdea();
        commands.cli(owner,confirm("/accept 1"));
        var old=snapshot(issue(1,"first"));
        var created=issue(13,IDEA.body(),1);
        created.content().put("title",IDEA.title()).putArray("labels");
        when(github.read(REPO)).thenReturn(old,old,snapshot(issue(1,"first"),created));
        when(writer.createIssue(REPO,IDEA)).thenReturn(json.createObjectNode().put("number",13)
                .put("id",created.id()).put("repository_url","https://api.github.com/repos/"+REPO)
                .put("title",IDEA.title()).put("body",IDEA.body()));
        ideas.publishOne();
        for (int i=0;i<100 && project.status(owner).syncing();i++) Thread.sleep(25);
        assertThat(commands.cli(owner,"/idea 1")).contains("жду сверки");
        assertThat(project.status(owner).approved()).isZero();
        db.update("UPDATE github_projects SET last_attempt_at=now()-interval '30 seconds'");
        ideas.publishOne();
        for (int i=0;i<100 && project.status(owner).syncing();i++) Thread.sleep(25);
        assertThat(project.issue(owner,13).decision()).isEqualTo("APPROVED");
        assertThat(commands.cli(owner,"/idea 1")).contains("передано в бэклог","/issue 13");
        verify(writer,times(1)).createIssue(REPO,IDEA);
        verify(writer,times(1)).addBlocker(REPO,13,8300000001L);
    }

    @Test
    void expiredReceiptNeedsSeparateOwnerApprovalEvenAfterExactIssueAppears() {
        stageIdea();
        db.update("""
                UPDATE project_ideas SET state='SENT',issue_number=13,github_id=8300000013,
                    sent_at=now()-interval '3 minutes' WHERE id=1
                """);
        project.sync(owner);
        assertThat(commands.cli(owner,"/idea 1")).contains("ручная проверка");
        var created=issue(13,IDEA.body(),1);
        created.content().put("title",IDEA.title()).putArray("labels");
        when(github.read(REPO)).thenReturn(snapshot(issue(1,"first"),created));
        project.sync(owner);
        assertThat(project.issue(owner,13).decision()).isEqualTo("PROPOSED");
        assertThat(commands.cli(owner,"/idea 1")).contains("ручная проверка");
        commands.cli(owner,confirm("/approve 13"));
        project.sync(owner);
        assertThat(project.issue(owner,13).decision()).isEqualTo("APPROVED");
        assertThat(commands.cli(owner,"/idea 1")).contains("передано в бэклог","/issue 13");
        verify(writer,never()).createIssue(any(),any());
    }

    @Test
    void rejectionAndStaleCodesCannotPublish() {
        stageIdea();
        assertThat(commands.telegram(owner,"/decline 1",100)).contains("10 минут");
        var stale=confirm("/accept 1");
        var reject=confirm("/decline 1");
        assertThat(commands.cli(owner,stale)).contains("недействителен");
        assertThat(commands.cli(owner,reject)).contains("отклонена");
        ideas.publishOne();
        verify(writer,never()).createIssue(any(),any());
    }

    @Test
    void ambiguousIssuePostDoesNotRetryOrApprove() {
        stageIdea();
        commands.cli(owner,confirm("/accept 1"));
        when(writer.createIssue(REPO,IDEA)).thenThrow(new DeliveryGitHub.Unavailable());
        ideas.publishOne();
        ideas.publishOne();
        verify(writer,times(1)).createIssue(REPO,IDEA);
        assertThat(commands.cli(owner,"/idea 1")).contains("ручная проверка");
        assertThat(project.status(owner).approved()).isZero();
    }

    @Test
    void incompleteDependencySyncDoesNotTransferApproval() {
        stageIdea();
        var id=db.queryForObject("SELECT id FROM project_ideas",Integer.class);
        db.update("""
                UPDATE project_ideas SET state='SENT',issue_number=15,github_id=8300000015,
                    sent_at=now()-interval '10 seconds' WHERE id=?
                """,id);
        var created=issue(15,IDEA.body());
        created.content().put("title",IDEA.title()).putArray("labels");
        when(github.read(REPO)).thenReturn(snapshot(issue(1,"first"),created));
        project.sync(owner);
        assertThat(project.issue(owner,15).decision()).isEqualTo("PROPOSED");
        assertThat(commands.cli(owner,"/idea 1")).contains("ручная проверка");
    }

    @Test
    void accessDeniedRequiresExplicitReconfirmationAndDuplicatesBlockPublication() {
        stageIdea();
        commands.cli(owner,confirm("/accept 1"));
        when(writer.createIssue(REPO,IDEA)).thenThrow(new DeliveryGitHub.IssueDenied());
        ideas.publishOne();
        ideas.publishOne();
        assertThat(commands.cli(owner,"/ideas")).contains("права Issues");
        commands.cli(owner,confirm("/accept 1"));
        var duplicate=issue(16,"other");
        duplicate.content().put("title","[G16] "+IDEA.title());
        when(github.read(REPO)).thenReturn(snapshot(issue(1,"first"),duplicate));
        ideas.publishOne();
        verify(writer,times(1)).createIssue(REPO,IDEA);
        assertThat(project.issue(owner,16).decision()).isEqualTo("PROPOSED");
        assertThat(project.status(owner).approved()).isZero();
    }

    private String confirm(String cmd) {
        String preview = commands.cli(owner, cmd);
        assertThat(preview).contains("10 минут");
        return preview.lines().toList().getLast();
    }

    private UUID stoppedDevelopment(DevelopmentGit git) {
        configure(false,git);
        when(github.read(REPO)).thenReturn(snapshot(issue(1,"Сборка")));
        project.sync(owner);
        commands.cli(owner,confirm("/approve 1"));
        UUID workspace=UUID.randomUUID(),chat=UUID.randomUUID(),plan=UUID.randomUUID(),review=UUID.randomUUID();
        UUID source=UUID.randomUUID(),stopped=UUID.randomUUID();
        db.update("INSERT INTO workspaces(id,owner_id,label) VALUES (?,?,'test')",workspace,owner);
        db.update("INSERT INTO conversations(id,owner_id,workspace_id,title) VALUES (?,?,?,'test')",chat,owner,workspace);
        for (var id: List.of(plan,review,source,stopped)) db.update("""
                INSERT INTO tasks(id,owner_id,conversation_id,workspace_id,source,idempotency_key,text,trace_id,
                    status,started_at,deadline,finished_at,answer,iterations)
                VALUES(?,?,?,?,'BACKGROUND',?,'part',repeat('a',32),'SUCCEEDED',now(),now()+interval '1 minute',now(),'ok',1)
                """,id,owner,chat,workspace,id.toString());
        db.update("""
                INSERT INTO project_task_links(task_id,project_id,number,revision,decision_version)
                SELECT ?,project_id,number,revision,decision_version FROM project_issue_versions WHERE number=1
                """,plan);
        db.update("""
                INSERT INTO project_analyses(task_id,base_sha,sources,report,markdown,diagram,author_model)
                VALUES(?,repeat('a',40),'{}','{"steps":["Сборка"],"checks":[{"n":1,"step":1}]}','plan','diagram','astra')
                """,plan);
        db.update("""
                INSERT INTO project_task_links(task_id,project_id,number,revision,decision_version,stage,review_of)
                SELECT ?,project_id,number,revision,decision_version,'PLAN_REVIEW',? FROM project_issue_versions WHERE number=1
                """,review,plan);
        db.update("""
                INSERT INTO project_plan_reviews(task_id,reviewer_model,passed,report)
                VALUES(?,'sol',true,'{"globalFix":"","checks":[{"n":1,"reason":"Принято","fix":""}]}')
                """,review);
        for (var id:List.of(source,stopped)) {
            UUID previous=id.equals(source) ? null : source;
            db.update("""
                    INSERT INTO project_task_links(task_id,project_id,number,revision,decision_version,stage,dev_review,
                                                   dev_turn,dev_retry_of,dev_context_source)
                    SELECT ?,project_id,number,revision,decision_version,'DEVELOPMENT',?,1,?,?
                    FROM project_issue_versions WHERE number=1
                    """,id,review,previous,previous);
            db.update("""
                    INSERT INTO project_development_steps(task_id,commit_sha,outcome,summary,files,checks,context_info)
                    VALUES(?,repeat('a',40),'BLOCKED','stop','[]','check',
                           '{"round":2,"bytes":62000,"visible":["tests/b.md"],"requested":["scripts/a.py"],"pressure":{"slices":{
                             "scripts/a.py":{"start":0,"end":10,"total":30}}}}')
                    """,id);
            if (previous==null) db.update("""
                    INSERT INTO project_context_requests(task_id,round_no,paths,origin)
                    VALUES(?,2,'["scripts/a.py","tests/b.md"]','MODEL')
                    """,id);
        }
        db.update("INSERT INTO llm_budget_days(budget_day,limit_usd) VALUES(current_date,35)");
        db.update("""
                INSERT INTO llm_budget_calls(id,budget_day,task_id,workload,model,operation,started_at,
                    finished_at,state,maximum_usd,cost_usd,routing_reason)
                VALUES(gen_random_uuid(),current_date,?,'BACKGROUND','sol','CHAT',now(),now(),'SETTLED',1.96,0.01,'DEVELOPMENT')
                """,stopped);
        return stopped;
    }

    @Test
    void refocusPreviewsTheStoppedCommitAndResumesOnlyOnceOnTheSameRound() throws Exception {
        var git=mock(DevelopmentGit.class);
        var stopped=stoppedDevelopment(git);
        when(git.load(any(),eq(REPO)))
                .thenReturn(Map.of("scripts/a.py","x ".repeat(31000),"tests/b.md","data"))
                .thenReturn(Map.of("scripts/a.py","x".repeat(30000),"tests/b.md","y".repeat(34000)));
        assertThat(commands.cli(owner,"/changes 1")).contains("Только чтение","/refocus 1");
        assertThat(commands.cli(owner,"/refocus 1 ../secret")).contains("точный путь");
        assertThat(commands.cli(owner,"/refocus 1 tests/b.md")).contains("Нет остановки");
        assertThat(commands.cli(owner,"/refocus 1 scripts/a.py")).contains("не помещается целиком");
        assertThat(scheduler.next()).isNull();
        var confirm=confirm("/refocus 1 scripts/a.py");
        assertThat(scheduler.next()).isNull();
        assertThat(commands.telegram(owner,confirm,41)).contains("Код недействителен");
        assertThat(commands.cli(owner,confirm)).contains("Планировщик продолжит");
        assertThat(commands.cli(owner,confirm)).contains("Нет остановки");
        var next=scheduler.next();
        assertThat(next.contextSource()).isEqualTo(stopped);
        assertThat(next.turn()).isOne();
        assertThat(next.contextRound()).isEqualTo(2);
        assertThat(db.queryForObject("SELECT reading->>'edit' FROM project_context_requests WHERE origin='OWNER'",String.class))
                .isEqualTo("scripts/a.py");
        assertThat(db.queryForObject("SELECT count(*) FROM llm_budget_calls",Integer.class)).isOne();
        verifyNoInteractions(tasks);
    }

    @Test
    void ownerCanRestoreBeforeFirstSupplementWithoutAdvancingRound() throws Exception {
        var git=mock(DevelopmentGit.class);
        var stopped=stoppedDevelopment(git);
        when(admission.check(ChatRequest.Purpose.DEVELOPMENT)).thenReturn(new ProjectAdmission.Decision(true,"ok"));
        db.update("UPDATE project_task_links SET dev_context_source=NULL WHERE task_id=?",stopped);
        db.update("UPDATE project_development_steps SET context_info='{\"round\":0,\"bytes\":48000,\"visible\":[]}' WHERE task_id=?",stopped);
        when(git.load(any(),eq(REPO))).thenReturn(Map.of("game/Client/Main.cs","client"));
        commands.cli(owner,confirm("/refocus 1 game/Client/Main.cs"));
        assertThat(commands.cli(owner,"/progress 1")).contains("по выбору владельца");
        var next=scheduler.next();
        assertThat(next.contextSource()).isEqualTo(stopped);
        assertThat(next.contextRound()).isZero();
        assertThat(db.queryForObject("""
                SELECT origin='OWNER' AND paths='[]' AND round_no=0 FROM project_context_requests WHERE task_id=?
                """,Boolean.class,stopped)).isTrue();
    }

    @Test
    void ownerCanRestoreAnOmittedNinthFileOnTheSameCommitWithoutUsingAnotherRound() throws Exception {
        var git=mock(DevelopmentGit.class);
        var stopped=stoppedDevelopment(git);
        String path="game/Client/Main.cs";
        var files=new java.util.TreeMap<String,String>();
        for (int i=0;i<8;i++) files.put("scripts/file"+i+".py","x".repeat(9000));
        db.update("UPDATE project_context_requests SET paths=?::jsonb",json.writeValueAsString(files.keySet()));
        files.put(path,"client");
        when(git.load(any(),eq(REPO))).thenReturn(files);
        assertThat(commands.cli(owner,"/refocus 1 game/Unknown.cs")).contains("снимок");
        assertThat(commands.cli(owner,"/refocus 1 .env")).contains("точный путь");
        String command=confirm("/refocus 1 "+path);
        assertThat(scheduler.next()).isNull();
        assertThat(commands.cli(owner,command)).contains("Планировщик продолжит");
        assertThat(commands.cli(owner,"/changes 1")).contains("владелец",path);
        var next=scheduler.next();
        assertThat(next.contextSource()).isEqualTo(stopped);
        assertThat(next.contextRound()).isEqualTo(2);
        assertThat(db.queryForObject("""
                SELECT jsonb_array_length(paths)=8 AND reading->>'edit'=? AND origin='OWNER'
                FROM project_context_requests WHERE task_id=?
                """,Boolean.class,path,stopped)).isTrue();
        verifyNoInteractions(tasks);
    }

    @Test
    void automaticRecoveryRequiresPreviousFullReadAndIsDurableAcrossRestarts() throws Exception {
        var git=mock(DevelopmentGit.class);
        var task=stoppedDevelopment(git);
        var chat=db.queryForObject("SELECT conversation_id FROM tasks WHERE id=?",UUID.class,task);
        var workspace=db.queryForObject("SELECT workspace_id FROM tasks WHERE id=?",UUID.class,task);
        db.update("DELETE FROM project_development_steps WHERE task_id=?",task);
        db.update("UPDATE tasks SET status='RUNNING',finished_at=NULL,answer=NULL,iterations=NULL WHERE id=?",task);
        db.update("UPDATE project_development_steps SET context_info=jsonb_set(context_info,'{visible}','[\"game/A.cs\"]')");
        var sandbox=mock(com.aiassistant.sandbox.DevelopmentSandbox.class);
        var llm=mock(LlmClient.class);
        var developer=new ProjectDeveloper(db,admission,window,git,sandbox,github,json,llm,"sol",32768,63000);
        var context=new ExecutionContext(owner,chat,task,"a".repeat(32),workspace,"/workspace",Instant.now().plusSeconds(300)).asBackground();
        when(admission.check(ChatRequest.Purpose.DEVELOPMENT)).thenReturn(new ProjectAdmission.Decision(true,"ok"));
        when(github.resource(eq(REPO),eq(""),any())).thenReturn(json.createObjectNode().put("id",7000000000L).put("full_name",REPO));
        when(github.resource(eq(REPO),eq("/commits/HEAD"),any())).thenReturn(json.createObjectNode().put("sha","a".repeat(40)));
        when(git.load(any(),eq(REPO))).thenReturn(Map.of("scripts/a.py","a".repeat(27000),"tests/b.md","b".repeat(24500),
                "game/A.cs","x".repeat(14000),"game/B.cs","z".repeat(14000)));
        var route=com.aiassistant.budget.PlanRouting.planningRoute(ChatRequest.Purpose.DEVELOPMENT,true);
        var reasons=new java.util.ArrayDeque<>(List.of("Нужно решение владельца по game/A.cs","MISSING_FILE game/B.cs","MISSING_FILE game/A.cs"));
        when(llm.chat(any(),any())).thenAnswer(call -> new ChatResponse(new Message(Role.ASSISTANT,
                "{\"summary\":\"\",\"files\":[],\"requestedFiles\":[],\"blocked\":\""+reasons.remove()+"\"}",List.of(),null),FinishReason.STOP,null,route));
        assertThat(developer.run(context).request()).isNull();
        assertThat(developer.run(context).request()).isNull();
        var result=developer.run(context);
        assertThat(result.report().visible()).doesNotContain("game/A.cs");
        assertThat(result.request().recovery()).isTrue();
        assertThat(result.request().reading().edit()).isEqualTo("game/A.cs");
        assertThat(result.request().round()).isEqualTo(2);
        assertThat(developer.save(task,result,route)).isTrue();
        db.update("UPDATE tasks SET status='SUCCEEDED',finished_at=now(),answer='ok',iterations=1 WHERE id=?",task);
        var restarted=new ProjectDeveloper(db,admission,window,git,sandbox,github,json,llm,"sol",32768,63000);
        assertThat(restarted.canRecover(result.target(),1,0,0,"game/A.cs")).isFalse();
        assertThat(commands.cli(owner,"/changes 1")).contains("автовосстановление 1/1","game/A.cs");
        assertThat(commands.cli(owner,"/progress 1")).contains("автовосстановления");
        assertThat(scheduler.next().contextSource()).isEqualTo(task);
        verify(git,never()).advance(any(),any());
        verifyNoInteractions(tasks);
    }

    @Test
    void devlogCatchesUpAndDoesNotRepeatAnUncertainTelegramPost() throws Exception {
        when(github.read(REPO)).thenReturn(snapshot(issue(1,"private@example.com")));
        project.sync(owner);
        var w=mock(ProjectWindow.class);
        when(w.repository()).thenReturn(REPO);
        when(w.enabled()).thenReturn(true);
        when(w.owner()).thenReturn(owner);
        var site=mock(DevlogPages.class);
        var client=mock(com.aiassistant.interfaces.telegram.TelegramClient.class);
        var beans=new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        beans.registerSingleton("bot",client);
        when(client.postDevlog(anyString(),anyString())).thenReturn(
                new com.aiassistant.interfaces.telegram.TelegramClient.ChannelPost("UNCERTAIN",null,0));
        when(site.publish(anyString(),any(),anyString())).thenThrow(new java.io.IOException()).thenReturn("a".repeat(40));
        var service=new ProjectDevlog(db,w,new DevlogReport(db),site,beans.getBeanProvider(
                com.aiassistant.interfaces.telegram.TelegramClient.class),"Asia/Tomsk","2026-01-01","23:30",true,"@testchannel",true);
        service.tick(Instant.parse("2026-01-01T16:29:00Z"));
        verifyNoInteractions(client,site);
        var morning=Instant.parse("2026-01-02T03:00:00Z");
        service.tick(morning);
        assertThat(service.show(owner,REPO,"2026-01-01")).contains("сверка","повтора").doesNotContain("private@example.com");
        db.update("UPDATE project_devlog_outbox SET next_attempt=now()");
        service.tick(morning);
        service.tick(morning);
        verify(client,times(1)).postDevlog(anyString(),anyString());
        verify(site,times(2)).publish(eq(REPO),any(),anyString());
        assertThat(service.show(owner,REPO,"2026-01-01")).contains("gh-pages","01.01.2026");
        when(site.live(anyString(),any(),anyString())).thenReturn(true);
        db.update("UPDATE project_devlog_outbox SET next_attempt=now()");
        service.tick(morning);
        assertThat(service.show(owner,REPO,"2026-01-01")).contains("https://team.github.io/game/#2026-01-01");
        verify(client,times(1)).postDevlog(anyString(),anyString());
        verify(site,times(2)).publish(eq(REPO),any(),anyString());
        assertThat(db.queryForObject("SELECT count(*) FROM project_devlogs",Integer.class)).isOne();
        service.stop();
    }

    @Test
    void plannerWaitsForProofAndSkipsCyclesMissingDependenciesAndEmptyCriteria() {
        var first = issue(1, "Closed");
        first.content().put("state", "closed").put("stateReason", "completed");
        var empty = issue(6, "No criteria");
        empty.content().putArray("criteria");
        when(github.read(REPO)).thenReturn(snapshot(first, issue(2, "Ready after delivery", 1),
                issue(3, "Cycle", 4), issue(4, "Cycle", 3), issue(5, "Unknown", 99), empty));
        project.sync(owner);
        scheduler.tick();
        assertThat(commands.cli(owner, "/progress")).contains("Жду одобрения", "№2", "ждёт №1");
        commands.cli(owner, confirm("/approve 2-6"));
        scheduler.tick();
        verifyNoInteractions(admission, tasks);
        assertThat(commands.cli(owner, "/progress 6")).contains("нет критериев");
        db.update("""
                INSERT INTO project_deliveries(project_id,number,revision,pull_request,merge_commit)
                SELECT project_id,number,revision,20,repeat('a',40) FROM project_backlog WHERE number=1
                """);
        assertThat(scheduler.next().number()).isEqualTo(2);
        commands.cli(owner, "/pause");
        assertThat(scheduler.next()).isNull();
        commands.cli(owner, "/resume");
        var lease = store.begin(owner, REPO);
        assertThat(scheduler.next()).isNull();
        store.failed(lease, ErrorCode.RATE_LIMITED);
        assertThat(scheduler.next()).isNull();
    }

    @Test
    void plannerRequiresFreshDataIncludingAfterWakeupAndSelectsPriorityBeforeNumber() {
        var high = issue(3, "high");
        high.content().put("priority", "P0");
        when(github.read(REPO)).thenReturn(snapshot(issue(1, "low"), issue(2, "low"), high));
        project.sync(owner);
        commands.cli(owner, confirm("/approve 1-3"));
        assertThat(scheduler.next().number()).isEqualTo(3);
        when(admission.check(com.aiassistant.contracts.llm.ChatRequest.Purpose.ANALYSIS)).thenReturn(new ProjectAdmission.Decision(false, "резерв владельца"));
        scheduler.tick();
        verifyNoInteractions(tasks);
        assertThat(commands.telegram(owner, "/progress", 7)).contains("№3", "резерв владельца");
        commands.cli(owner, confirm("/reject 3"));
        assertThat(scheduler.next().number()).isOne();
        db.update("UPDATE github_projects SET last_success_at=now()-interval '1 hour'");
        assertThat(scheduler.next()).isNull();
        project.sync(owner);
        assertThat(scheduler.next()).isNotNull();
        when(recovery.status().lastGapAt()).thenReturn(Instant.now().plusSeconds(1));
        assertThat(scheduler.next()).isNull();
    }

    @Test
    void waitingForOwnerAllowsOtherIssuesAndRevisionChangeRetiresOldQuestions() {
        when(github.read(REPO)).thenReturn(snapshot(issue(1, "first"), issue(2, "independent")),
                snapshot(issue(1, "changed"), issue(2, "independent")));
        project.sync(owner);
        commands.cli(owner, confirm("/approve 1-2"));
        UUID workspace = UUID.randomUUID();
        UUID chat = UUID.randomUUID();
        UUID task = UUID.randomUUID();
        db.update("INSERT INTO workspaces(id,owner_id,label) VALUES (?,?,'test')", workspace, owner);
        db.update("INSERT INTO conversations(id,owner_id,workspace_id,title) VALUES (?,?,?,'test')", chat,owner,workspace);
        db.update("""
                INSERT INTO tasks(id,owner_id,conversation_id,workspace_id,source,idempotency_key,text,trace_id,
                    status,started_at,deadline,finished_at,answer,iterations)
                VALUES(?,?,?,?,'BACKGROUND','analysis','analysis',repeat('a',32),'SUCCEEDED',now(),
                    now()+interval '1 minute',now(),'question',1)
                """, task, owner, chat, workspace);
        db.update("""
                INSERT INTO project_task_links(task_id,project_id,number,revision,decision_version)
                SELECT ?,project_id,number,revision,decision_version FROM project_issue_versions WHERE number=1
                """, task);
        db.update("""
                INSERT INTO project_analyses(task_id,base_sha,sources,report)
                VALUES(?,repeat('a',40),'{}','{}')
                """, task);
        db.update("""
                INSERT INTO project_questions(task_id,question,options)
                VALUES(?,'Размер поля?','["16×12","12×12"]')
                """, task);
        when(admission.check(com.aiassistant.contracts.llm.ChatRequest.Purpose.ANALYSIS)).thenReturn(new ProjectAdmission.Decision(true, "Astra"));
        assertThat(scheduler.next().number()).isEqualTo(2);
        assertThat(commands.cli(owner, "/questions 1")).contains("Размер поля?");
        assertThat(commands.cli(owner, "/answer 1 3")).contains("Проверьте номер");
        commands.cli(owner, "/pause");
        assertThat(commands.telegram(owner, "/questions", 1)).contains("Размер поля?");
        assertThat(questions.claim(owner, Instant.now())).isNull();
        commands.cli(owner, "/resume");
        project.sync(owner);
        assertThat(commands.cli(owner, "/answer 1 1")).contains("не записан");
        assertThat(commands.cli(owner, "/questions")).contains("Открытых вопросов нет");
        assertThat(db.queryForObject("SELECT count(answer) FROM project_questions", Integer.class)).isZero();
    }

    @Test
    void concurrentTicksEnqueueOnceAndChangedRequirementsRetireTheQueuedJob() throws Exception {
        UUID workspace = UUID.randomUUID();
        when(identity.workspaceFor(owner)).thenReturn(Optional.of(workspace));
        db.update("INSERT INTO workspaces(id,owner_id,label) VALUES (?,?,'test')", workspace, owner);
        when(github.read(REPO)).thenReturn(snapshot(issue(1, "first"), issue(2, "second")),
                snapshot(issue(1, "changed"), issue(2, "second")));
        project.sync(owner);
        commands.cli(owner, confirm("/approve 1-2"));
        when(admission.check(com.aiassistant.contracts.llm.ChatRequest.Purpose.ANALYSIS)).thenReturn(new ProjectAdmission.Decision(true, "Sol"));
        when(tasks.submitBackground(eq(owner), any(), anyString(), anyString(), any())).thenAnswer(call -> {
            UUID id = UUID.randomUUID();
            db.update("""
                    INSERT INTO tasks(id,owner_id,conversation_id,workspace_id,source,idempotency_key,text,trace_id)
                    VALUES (?,?,?,?,'BACKGROUND',?,?,repeat('a',32))
                    """, id, owner, call.getArgument(1), workspace, call.getArgument(3), call.getArgument(2));
            var job = mock(TaskView.class);
            when(job.getId()).thenReturn(id);
            return job;
        });
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(3)) {
            var runs = java.util.stream.IntStream.range(0, 3).mapToObj(i -> pool.submit(scheduler::tick)).toList();
            for (var run : runs) run.get(15, java.util.concurrent.TimeUnit.SECONDS);
        }
        verify(tasks, times(1)).submitBackground(eq(owner), any(), anyString(), anyString(), any());
        assertThat(scheduler.next()).isNull();
        assertThat(commands.cli(owner, "/progress 1")).contains("анализ в очереди");
        project.sync(owner);
        scheduler.tick();
        assertThat(db.queryForList("SELECT status FROM tasks ORDER BY created_at", String.class))
                .containsExactly("FAILED", "QUEUED");
        assertThat(commands.cli(owner, "/progress 1")).contains("на рассмотрении", "ред. 2");
        assertThat(commands.cli(owner, "/progress 2")).contains("анализ в очереди");
        assertThat(db.queryForObject("SELECT last_dialog_number FROM owners", Integer.class)).isZero();
    }

    @Test
    void previewBindsTheExactRangeRevisionsChannelAndDecisionAndExpires() {
        var first = issue(1, "Поле");
        when(github.read(REPO)).thenReturn(snapshot(first, issue(2, "Ход", 1)),
                snapshot(first, issue(2, "Новый ход", 1)));
        project.sync(owner);
        String stale = confirm("/approve 1-2");
        assertThat(project.status(owner).proposed()).isEqualTo(2);
        project.sync(owner);
        assertThat(commands.cli(owner, stale)).contains("Ничего не изменено");
        assertThat(project.status(owner).approved()).isZero();
        String valid = confirm("/approve 1-2");
        assertThat(commands.telegram(owner, valid, 10)).contains("Ничего не изменено");
        assertThat(commands.cli(owner, valid.replace("1-2 ", "2 "))).contains("Ничего не изменено");
        assertThat(commands.cli(owner, valid.replace("approve", "reject"))).contains("Ничего не изменено");
        assertThat(commands.cli(owner, valid)).contains("Изменено задач — 2");
        assertThat(commands.cli(owner, valid)).contains("Ничего не изменено");
        assertThat(project.status(owner).approved()).isEqualTo(2);
        String reject = confirm("/reject 2");
        db.update("UPDATE project_previews SET expires_at=now()-interval '1 second'");
        assertThat(commands.cli(owner, reject)).contains("Ничего не изменено");
        assertThat(commands.cli(owner, confirm("/reject 2"))).contains("Отклонено");
        assertThat(project.status(owner).approved()).isOne();
        assertThat(project.status(owner).rejected()).isOne();
        assertThat(project.status(owner).open()).isEqualTo(2);
        assertThat(commands.cli(owner, "/issue 2")).contains("Отклонено", "Новый ход", "Зависимости · №1");
        assertThat(db.queryForObject("SELECT count(*) FROM project_actions", Integer.class)).isEqualTo(2);
        assertThat(db.queryForObject("SELECT count(*) FROM tasks", Integer.class)).isZero();
    }

    @Test
    void invalidRangesClosedIssuesAndUnavailableSnapshotsCannotGrantApproval() {
        var closed = issue(2, "Закрыта");
        closed.content().put("state", "closed");
        when(github.read(REPO)).thenReturn(snapshot(issue(1, "Поле"), closed))
                .thenThrow(PublicApiHttp.failure(ErrorCode.RATE_LIMITED, "private", true));
        project.sync(owner);
        for (String arg : List.of("0", "2-1", "1-21", "1-3", "1-2", "99999999999", "1 123")) {
            assertThat(commands.cli(owner, "/approve " + arg)).doesNotContain("10 минут");
        }
        assertThat(commands.cli(owner, "/issue 2")).contains("Закрыта в GitHub");
        assertThat(commands.cli(owner, "/issue 9")).contains("не найдена");
        assertThat(commands.cli(owner, "/backlog 2147483647")).contains("Проверьте номер");
        assertThat(commands.cli(owner, "/pause now")).contains("без аргументов");
        String valid = confirm("/approve 1");
        assertThatThrownBy(() -> project.sync(owner)).isInstanceOf(ContractException.class);
        assertThat(commands.cli(owner, valid)).contains("/sync");
        assertThat(project.status(owner).approved()).isZero();
        assertThatThrownBy(() -> commands.cli(UUID.randomUUID(), "/pause")).isInstanceOf(ContractException.class);
        assertThat(project.status(owner).paused()).isFalse();
    }

    @Test
    void pauseSurvivesSyncAndReplayedTelegramMessagesDoNotRestoreOldState() {
        when(github.read(REPO)).thenReturn(snapshot(issue(1, "Поле")));
        assertThat(commands.telegram(owner, "/pause", 7)).contains("на паузе");
        assertThat(project.sync(owner).paused()).isTrue();
        assertThat(commands.cli(owner, "/resume")).contains("Пауза снята");
        assertThat(commands.telegram(owner, "/pause", 7)).contains("уже обработано");
        assertThat(project.status(owner).paused()).isFalse();
        String earlier = confirm("/approve 1");
        String viaBot = commands.telegram(owner, "/reject 1", 8).lines().toList().getLast();
        assertThat(commands.telegram(owner, viaBot, 9)).contains("Отклонено");
        assertThat(commands.cli(owner, earlier)).contains("Ничего не изменено");
        assertThat(project.status(owner).rejected()).isOne();
    }

    @Test
    void syncIsIdempotentAndDecisionsStayWithTheirOriginalRevision() {
        var first = issue(1, "Поле");
        var next = issue(2, "Ход", 1);
        var comment = new GitHubIssues.Issue(2, next.id(), next.updatedAt().plusSeconds(10), next.content());
        var changed = new GitHubIssues.Issue(2, next.id(), comment.updatedAt(), issue(2, "Другой ход", 1).content());
        when(github.read(REPO)).thenReturn(snapshot(first, next), snapshot(first, next),
                snapshot(first, comment), snapshot(first, changed));
        var state = project.sync(owner);
        assertThat(state.open()).isEqualTo(2);
        assertThat(state.proposed()).isEqualTo(2);
        assertThat(state.criteria()).isEqualTo(2);
        assertThat(state.dependencies()).isOne();
        assertThat(db.queryForObject("SELECT blocked_by FROM project_dependencies WHERE number=2", Integer.class)).isOne();
        var page = project.issues(owner, new PageRequest(0, 1));
        assertThat(page.isHasMore()).isTrue();
        assertThat(page.getItems().getFirst().details().has("body")).isFalse();
        assertThat(project.issues(owner, new PageRequest(1, 1)).getItems().getFirst().number()).isEqualTo(2);
        assertThat(project.issue(owner, 2).decision()).isEqualTo("PROPOSED");
        db.update("UPDATE project_issue_versions SET decision='APPROVED' WHERE number=2");
        project.sync(owner);
        project.sync(owner);
        assertThat(project.issue(owner, 2).decision()).isEqualTo("APPROVED");
        assertThat(project.issue(owner, 2).revision()).isOne();
        assertThat(project.sync(owner).proposed()).isEqualTo(2);
        assertThat(project.issue(owner, 2).revision()).isEqualTo(2);
        assertThat(project.issue(owner, 2).details().path("body").asText()).isEqualTo("Другой ход");
        assertThat(db.queryForObject("SELECT count(*) FROM project_issue_versions", Integer.class)).isEqualTo(3);
        assertThat(db.queryForObject("SELECT decision FROM project_issue_versions WHERE number=2 AND revision=1",
                String.class)).isEqualTo("APPROVED");
        assertThat(db.queryForObject("SELECT count(*) FROM tasks", Integer.class)).isZero();
        assertThatThrownBy(() -> project.sync(UUID.randomUUID())).isInstanceOf(ContractException.class);
        assertThat(store.list(UUID.randomUUID(), REPO, null, new PageRequest(0, 20)).getItems()).isEmpty();
    }

    @Test
    void changedBlockersClosedMissingAndReappearingIssuesRemainDistinct() {
        var first = issue(1, "one");
        var closed = issue(1, "one");
        closed.content().put("state", "closed").put("stateReason", "not_planned");
        var second = issue(2, "two");
        when(github.read(REPO)).thenReturn(snapshot(first, issue(2, "two", 1)), snapshot(closed, second),
                snapshot(second), snapshot(first, second));
        project.sync(owner);
        assertThat(project.sync(owner).closed()).isOne();
        assertThat(project.issue(owner, 2).revision()).isEqualTo(2);
        assertThat(project.status(owner).dependencies()).isZero();
        assertThat(project.sync(owner).missing()).isOne();
        assertThatThrownBy(() -> project.issue(owner, 1)).isInstanceOf(ContractException.class);
        assertThat(project.sync(owner).missing()).isZero();
        assertThat(project.issue(owner, 1).revision()).isEqualTo(3);
        assertThat(project.issue(owner, 1).decision()).isEqualTo("PROPOSED");
    }

    @Test
    void failedReadAndFailedTransactionKeepLastGoodSnapshotAndRespectBackoff() {
        var first = issue(1, "old");
        var second = issue(2, "two", 1);
        var impostor = new GitHubIssues.Issue(2, 55, second.updatedAt(), second.content());
        when(github.read(REPO)).thenReturn(snapshot(first, second), snapshot(issue(1, "new"), impostor))
                .thenThrow(PublicApiHttp.failure(ErrorCode.RATE_LIMITED, "private provider message", true));
        var good = project.sync(owner);
        assertThatThrownBy(() -> project.sync(owner)).isInstanceOf(ContractException.class);
        assertThat(project.issue(owner, 1).details().path("body").asText()).isEqualTo("old");
        assertThat(project.status(owner).lastError()).isEqualTo("CONFLICT");
        assertThatThrownBy(() -> project.sync(owner)).isInstanceOf(ContractException.class);
        assertThatThrownBy(() -> project.sync(owner)).isInstanceOf(ContractException.class);
        verify(github, times(3)).read(REPO);
        var status = project.status(owner);
        assertThat(status.lastError()).isEqualTo("RATE_LIMITED");
        assertThat(status.lastSuccessAt()).isEqualTo(good.lastSuccessAt());
        assertThat(status.dependencies()).isOne();
        assertThat(status.syncing()).isFalse();
    }

    @Test
    void leasePreventsOverlapAndAnExpiredRunCannotOverwriteANewerImport() {
        var stale = store.begin(owner, REPO);
        assertThatThrownBy(() -> store.begin(owner, "TEAM/Game")).isInstanceOf(ContractException.class);
        db.update("UPDATE github_projects SET lease_until=now()-interval '1 second'");
        var fresh = store.begin(owner, REPO);
        store.failed(stale, ErrorCode.INTERNAL_ERROR);
        assertThat(project.status(owner).syncing()).isTrue();
        store.publish(fresh, snapshot(issue(1, "new")));
        assertThatThrownBy(() -> store.publish(stale, snapshot())).isInstanceOf(ContractException.class);
        assertThat(project.status(owner).open()).isOne();
        var other = store.begin(owner, REPO);
        assertThatThrownBy(() -> store.publish(other, new GitHubIssues.Snapshot(42L, List.of())))
                .isInstanceOf(ContractException.class);
        assertThat(project.status(owner).open()).isOne();
    }

    @Test
    void legacyPlansNeedConsentAndACriticalFindingBlocksDevelopmentEvenAfterRestarts() {
        when(github.read(REPO)).thenReturn(snapshot(issue(1, "Запуск клиента")));
        project.sync(owner);
        commands.cli(owner, confirm("/approve 1"));
        UUID workspace = UUID.randomUUID(), chat = UUID.randomUUID();
        UUID plan = UUID.randomUUID(), review = UUID.randomUUID();
        db.update("INSERT INTO workspaces(id,owner_id,label) VALUES (?,?,'test')", workspace, owner);
        db.update("INSERT INTO conversations(id,owner_id,workspace_id,title) VALUES (?,?,?,'test')", chat,owner,workspace);
        for (var id : List.of(plan, review)) {
            db.update("""
                    INSERT INTO tasks(id,owner_id,conversation_id,workspace_id,source,idempotency_key,text,trace_id,
                        status,started_at,deadline,finished_at,answer,iterations)
                    VALUES(?,?,?,?,'BACKGROUND',?,'plan',repeat('a',32),'SUCCEEDED',now(),
                        now()+interval '1 minute',now(),'ok',1)
                    """, id, owner, chat, workspace, id.toString());
        }
        db.update("""
                INSERT INTO project_task_links(task_id,project_id,number,revision,decision_version)
                SELECT ?,project_id,number,revision,decision_version FROM project_issue_versions WHERE number=1
                """, plan);
        db.update("""
                INSERT INTO project_analyses(task_id,base_sha,sources,report,markdown,diagram)
                VALUES(?,repeat('a',40),'{}','{"steps":["Сборка C#"],"checks":[{"n":1,"step":1}],"risks":["отказ"]}',
                    'archived plan','old')
                """, plan);
        assertThat(commands.cli(owner, "/review 1")).contains("Архивный");
        assertThat(commands.cli(owner, "/diagram 1")).contains("Сборка C#");
        assertThat(scheduler.next()).isNull();
        db.update("UPDATE project_analyses SET author_model='chatgpt_plan/gpt-6.2-sol' WHERE task_id=?", plan);
        assertThat(scheduler.next().purpose().name()).isEqualTo("PLAN_REVIEW_ASTRA");
        db.update("""
                INSERT INTO project_task_links(task_id,project_id,number,revision,decision_version,stage,review_of)
                SELECT ?,project_id,number,revision,decision_version,'PLAN_REVIEW',? FROM project_issue_versions WHERE number=1
                """, review, plan);
        db.update("""
                INSERT INTO project_plan_reviews(task_id,reviewer_model,passed,report)
                VALUES(?,'chatgpt_plan/gpt-6.3-astra',false,
                    '{"globalFix":"","checks":[{"n":1,"reason":"Пустой тест","fix":"Проверить отказ"}]}')
                """, review);
        assertThat(commands.cli(owner, "/progress 1")).contains("нужна доработка");
        assertThat(commands.telegram(owner, "/review 1", 1)).contains("Проверить отказ");
        assertThat(scheduler.next()).isNull();
        assertThat(commands.cli(owner, "/revise 1")).contains("Доработка разрешена");
        assertThat(commands.cli(owner, "/revise 1")).contains("Нет прежнего");
        assertThat(scheduler.next().purpose().name()).isEqualTo("PLAN_REVISION_SOL");
        assertThat(scheduler.next().rework()).isOne();
        commands.cli(owner, "/pause");
        assertThat(scheduler.next()).isNull();
        commands.cli(owner, "/resume");
        commands.cli(owner, confirm("/reject 1"));
        assertThat(project.artifacts(owner, 1)).isNull();
        commands.cli(owner, confirm("/approve 1"));
        assertThat(scheduler.next().stage()).isEqualTo("ANALYSIS");
        assertThat(project.artifacts(owner, 1)).isNull();
        assertThat(db.queryForObject("SELECT count(*) FROM project_analyses", Integer.class)).isOne();
    }
}
