package com.aiassistant.project;

import com.aiassistant.config.OwnerIdentity;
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
        var tx = new DataSourceTransactionManager(source);
        var hours = new HostSchedule("UTC", "00:00", "00:00", Duration.ZERO);
        when(recovery.backgroundReady(any())).thenReturn(true);
        when(recovery.status()).thenReturn(mock(HostRecovery.Report.class));
        var window = new ProjectWindow(identity, hours, recovery, REPO, Duration.ofMinutes(15), true, false, false, Duration.ofMinutes(5));
        scheduler = new ProjectScheduler(db, tx, window, identity, tasks, admission, mock(ProjectDeveloper.class), true, "", "");
        questions = new ProjectQuestions(db, json, tx, window, "Asia/Tomsk", "18:00", "22:00", true);
        commands = new ProjectCommands(project, new ProjectControls(db, tx, window, json, tasks), new ProjectProgress(project, scheduler, db, json),
                questions, mock(ProjectDevlog.class), mock(ProjectDelivery.class), "Asia/Tomsk");
    }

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

    private String confirm(String cmd) {
        String preview = commands.cli(owner, cmd);
        assertThat(preview).contains("10 минут");
        return preview.lines().toList().getLast();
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
