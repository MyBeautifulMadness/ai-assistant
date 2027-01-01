package com.aiassistant.budget;

import com.aiassistant.budget.subscription.SubscriptionLimits;
import com.aiassistant.budget.subscription.SubscriptionMonitor;
import com.aiassistant.context.TokenCalibration;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.ChatRequest;
import com.aiassistant.contracts.llm.ChatRequest.Purpose;
import com.aiassistant.contracts.llm.Message;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.contracts.llm.TokenUsage;
import com.aiassistant.gateway.LiteLlmClient;
import com.aiassistant.observability.TaskTelemetry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "BUDGET_TEST_DB_URL", matches = "jdbc:postgresql:.+")
class BudgetControllerTest {
    private static final String ASTRA = "chatgpt_plan/gpt-6.3-astra";
    private static final String SOL = "chatgpt_plan/gpt-6.2-sol";
    private static final String MINI = "openai/gpt-4o-mini";
    private static final Instant START = Instant.parse("2026-12-22T17:00:00Z");
    private final String schema = "budget_" + UUID.randomUUID().toString().replace("-", "");
    private final ExecutionContext owner = new ExecutionContext(UUID.randomUUID(), UUID.randomUUID(),
            UUID.randomUUID(), "1234567890abcdef".repeat(2), UUID.randomUUID(), ".", Instant.parse("2099-01-01T00:00:00Z"));
    private JdbcTemplate admin;
    private JdbcTemplate db;
    private DataSourceTransactionManager transactions;
    private OwnerActivity activity;
    private SubscriptionMonitor monitor;

    @BeforeEach
    void setup() {
        String url = System.getenv("BUDGET_TEST_DB_URL");
        String password = System.getenv("BUDGET_TEST_DB_PASSWORD");
        admin = new JdbcTemplate(new DriverManagerDataSource(url, "postgres", password));
        admin.execute("CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public");
        admin.execute("CREATE SCHEMA " + schema);
        var source = new DriverManagerDataSource(url + "?currentSchema=" + schema + ",public", "postgres", password);
        Flyway.configure().dataSource(source).defaultSchema(schema).load().migrate();
        db = new JdbcTemplate(source);
        transactions = new DataSourceTransactionManager(source);
        activity = new OwnerActivity(db, "Asia/Tomsk", "16:00", "00:00", Duration.ofMinutes(30));
        monitor = mock(SubscriptionMonitor.class);
        when(monitor.current()).thenReturn(new SubscriptionLimits(SubscriptionLimits.State.DISABLED,
                "Asia/Tomsk", null, null));
    }

    @AfterEach
    void cleanup() {
        admin.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }

    private BudgetController at(Instant instant, String limit) {
        return new BudgetController(db, transactions, new BigDecimal(limit),
                Clock.fixed(instant, ZoneId.of("Asia/Tomsk")), activity, monitor,
                new SubscriptionPacer(db, 15, Duration.ofMinutes(1)));
    }

    @Test
    void forecastUsesFinishedBackgroundTasksAndIncludesEarlierAttemptsAndCacheDiscounts() {
        var now = START.plusSeconds(12 * 3600);
        var controller = at(now, "35");
        snapshot(now, now.plusSeconds(66 * 3600), 55);
        controller.observeChatRoutes(ASTRA, SOL);
        var day = controller.status().day();
        assertThat(controller.status().getForecast().spendUsd()).isNull();
        db.update("INSERT INTO owners(id) VALUES (?)", owner.getOwnerId());
        db.update("INSERT INTO workspaces(id,owner_id,label) VALUES (?,?,'work')",
                owner.getWorkspaceId(), owner.getOwnerId());
        db.update("INSERT INTO conversations(id,owner_id,workspace_id,title) VALUES (?,?,?,'example')",
                owner.getConversationId(), owner.getOwnerId(), owner.getWorkspaceId());
        db.update("INSERT INTO llm_budget_days(budget_day,limit_usd) VALUES (?,35)", day);
        db.update("""
                INSERT INTO tasks(id, owner_id, conversation_id, workspace_id, source, idempotency_key, text,
                        trace_id, background_purpose, status, created_at)
                SELECT gen_random_uuid(),?,?,?,'BACKGROUND','job-'||i,'test',repeat('1',32),'DEVELOPMENT',
                        'QUEUED',? FROM generate_series(1,8) i
                """, owner.getOwnerId(), owner.getConversationId(), owner.getWorkspaceId(), Timestamp.from(START));
        assertThat(controller.status().getForecast().reason()).contains("3 завершённые");
        db.update("""
                UPDATE tasks SET status='SUCCEEDED',answer='ok',started_at=?,deadline=?,finished_at=?,
                    iterations=2,prior_run_ms=5000 WHERE idempotency_key IN ('job-1','job-2','job-3')
                """, Timestamp.from(now.minusSeconds(610)), Timestamp.from(now.minusSeconds(310)),
                Timestamp.from(now.minusSeconds(600)));
        db.update("""
                INSERT INTO llm_budget_calls(id,budget_day,task_id,workload,model,operation,started_at,
                    finished_at,state,maximum_usd,cost_usd,routing_reason)
                SELECT gen_random_uuid(),?,t.id,'BACKGROUND',?,'CHAT',t.started_at,t.finished_at,'SETTLED',
                       1.96,CASE WHEN n=1 THEN 0.030 ELSE 0.0205 END,'DEVELOPMENT'
                FROM tasks t CROSS JOIN generate_series(1,2) n WHERE t.status='SUCCEEDED'
                """, day, SOL);
        var status = controller.status();
        assertThat(status.insights().completedToday()).isEqualTo(3);
        var profile = status.insights().profiles().getFirst();
        assertThat(profile.model()).isEqualTo(SOL);
        assertThat(profile.tasks()).isEqualTo(3);
        assertThat(profile.meanCalls()).isEqualByComparingTo("2");
        assertThat(profile.meanSeconds()).isEqualByComparingTo("15");
        assertThat(profile.meanCostUsd()).isEqualByComparingTo("0.0505");
        assertThat(status.backgroundPlan().usage().spentUsd()).isEqualByComparingTo("0.1515");
        assertThat(status.backgroundPlan().meanCallUsd()).isEqualByComparingTo("0.02525");
        assertThat(status.getForecast().matchedTasks()).isEqualTo(5);
        assertThat(status.getForecast().spendUsd()).isEqualByComparingTo("0.404");
        assertThat(status.getForecast().intervalSeconds()).isGreaterThanOrEqualTo(status.subscription().intervalSeconds());
        assertThat(status.getText()).contains("Прогноз по 5 из 5", "Разработка", "вызовов 2");
        var hold = controller.reservePlan(owner.asBackground(), Purpose.DEVELOPMENT, 400, 100);
        var during = controller.status().backgroundPlan().usage();
        assertThat(during.usedPercent()).isEqualByComparingTo(status.backgroundPlan().usage().usedPercent());
        assertThat(during.unconfirmedUsd()).isEqualByComparingTo("1.96");
        hold.close();
        assertThat(controller.status().backgroundPlan().usage().unconfirmedUsd()).isEqualByComparingTo("1.96");
    }

    @Test
    void observesTheActualSlotsOnlyAndSkipsSleepingHoursAcrossRestart() {
        var host = new com.aiassistant.host.HostSchedule("Asia/Tomsk", "10:00", "00:00", Duration.ofMinutes(30));
        var recovery = mock(com.aiassistant.host.HostRecovery.class);
        var report = mock(com.aiassistant.host.HostRecovery.Report.class);
        when(recovery.status()).thenReturn(report);
        when(recovery.backgroundReady(any())).thenReturn(true);
        var project = mock(com.aiassistant.project.ProjectWindow.class);
        var sampler = new BackgroundSampler(db, host, recovery, project, "Asia/Tomsk");
        var morning = START.plusSeconds(10 * 3600);
        sampler.tick(START);
        sampler.tick(morning);
        sampler.tick(morning.plusSeconds(100));
        sampler.stop();
        var afterRestart = new BackgroundSampler(db, host, recovery, project, "Asia/Tomsk");
        afterRestart.tick(morning.plusSeconds(200));
        afterRestart.tick(morning.plusSeconds(7200));
        afterRestart.tick(START.plusSeconds(23 * 3600 + 1800));
        afterRestart.stop();
        assertThat(db.queryForObject("SELECT count(*) FROM background_observations", Integer.class)).isEqualTo(2);
        assertThat(db.queryForObject("SELECT count(*) FROM background_observations WHERE demand", Integer.class)).isZero();
    }

    @Test
    void weeklyAdviceIgnoresSleepEmptyQueueOutagesUnconfirmedCallsAndTodayAndNeverChangesLimit() {
        var now = START.plusSeconds(12 * 3600);
        var controller = at(now, "35");
        controller.observeChatRoutes(ASTRA, SOL);
        var day = controller.status().day();
        for (int age = 0; age <= 8; age++) {
            var d = day.minusDays(age);
            db.update("INSERT INTO llm_budget_days(budget_day,limit_usd) VALUES (?,35)", d);
            db.update("""
                    INSERT INTO llm_budget_calls(id,budget_day,task_id,workload,model,operation,started_at,
                            finished_at,state,maximum_usd,cost_usd,routing_reason)
                    SELECT gen_random_uuid(),?,gen_random_uuid(),'BACKGROUND',?,'CHAT',now(),now(),
                        'SETTLED',1.96,0.04,'DEVELOPMENT' FROM generate_series(1,400)
                    """, d, SOL);
            db.update("""
                    INSERT INTO background_observations(budget_day,slot,healthy,demand,owner_busy)
                    SELECT ?,i,?,?,false FROM generate_series(1,?) i
                    """, d, age != 4, age != 5, age == 6 ? 40 : 288);
        }
        db.update("""
                UPDATE llm_budget_calls SET state='UNKNOWN',cost_usd=null WHERE budget_day IN (?,?)
                """, day.minusDays(7), day.minusDays(3));
        var initial = controller.status().insights().recommendation();
        assertThat(initial.eligibleDays()).isEqualTo(2);
        assertThat(initial.suggestedDailyUsd()).isNull();
        db.update("UPDATE llm_budget_calls SET state='SETTLED',cost_usd=0.04 WHERE budget_day=?", day.minusDays(3));
        var after = controller.status();
        assertThat(after.backgroundPlan().samples()).isEqualTo(24);
        assertThat(after.backgroundPlan().meanCallUsd()).isEqualByComparingTo("0.04");
        assertThat(after.insights().recommendation().eligibleDays()).isEqualTo(3);
        assertThat(after.insights().recommendation().suggestedDailyUsd()).isEqualByComparingTo("25.62");
        assertThat(after.limitUsd()).isEqualByComparingTo("35");
        assertThat(db.queryForObject("SELECT count(*) FROM llm_budget_days WHERE limit_usd <> 35",
                Integer.class)).isZero();
    }

    @Test
    void cbrRefreshSurvivesSleepRestartAndOutageWithoutPersistingFallbacks() throws Exception {
        var source = mock(CbrClient.class);
        var rates = new CbrRateService(db, source, "Asia/Tomsk", false);
        var day = START.atZone(ZoneId.of("Asia/Tomsk")).toLocalDate();
        var yesterday = day.minusDays(1);
        var next = day.plusDays(1);
        db.update("INSERT INTO llm_budget_days (budget_day,limit_usd) VALUES (?,35)", yesterday);
        when(source.fetch(yesterday)).thenReturn(new CbrClient.Quote(yesterday, new BigDecimal("78.50")));
        when(source.fetch(day)).thenReturn(new CbrClient.Quote(day, new BigDecimal("81.40")));
        when(source.fetch(next)).thenThrow(new java.io.IOException("offline"))
                .thenReturn(new CbrClient.Quote(next, new BigDecimal("82.50")));
        rates.tick(START);
        rates.tick(START.plusSeconds(60));
        assertThat(rates.forDay(yesterday).rubPerUsd()).isEqualByComparingTo("78.50");
        assertThat(rates.forDay(yesterday.minusDays(1))).isNull();
        var restarted = new CbrRateService(db, source, "Asia/Tomsk", false);
        restarted.tick(START.plusSeconds(600));
        verify(source).fetch(day);
        verify(source).fetch(yesterday);
        Instant wake = START.plus(Duration.ofHours(34));
        restarted.tick(wake);
        restarted.tick(wake.plusSeconds(899));
        verify(source).fetch(next);
        assertThat(restarted.forDay(next).budgetDay()).isEqualTo(day);
        assertThat(db.queryForObject("SELECT count(*) FROM cbr_usd_rates", Integer.class)).isEqualTo(2);
        restarted.tick(wake.plusSeconds(900));
        restarted.tick(wake.plusSeconds(3600));
        verify(source, times(2)).fetch(next);
        assertThat(restarted.forDay(next).rubPerUsd()).isEqualByComparingTo("82.50");
        assertThat(restarted.forDay(day).rubPerUsd()).isEqualByComparingTo("81.40");
    }

    @Test
    void hostHoursGateOnlyBackgroundAndShiftTheDailyTargetToWorkingHours() {
        var host = new com.aiassistant.host.HostSchedule("Asia/Tomsk", "10:00", "00:00", Duration.ofMinutes(30));
        var pacer = new SubscriptionPacer(db, 15, Duration.ofMinutes(1), host);
        var night = new BudgetController(db, transactions, new BigDecimal("100"),
                Clock.fixed(START.plusSeconds(5 * 3600), ZoneId.of("Asia/Tomsk")), activity, monitor, pacer);
        assertThat(night.status().nextBackgroundAt()).isEqualTo(START.plusSeconds(10 * 3600));
        assertThatThrownBy(() -> night.reserve(owner.asBackground(), MINI, true, 10, 0))
                .isInstanceOf(ContractException.class).hasMessageContaining("расписанию");
        night.reserve(owner, MINI, true, 10, 0).rejected();
        var status = BudgetStatus.calculate(java.time.LocalDate.of(2026, 12, 23), ZoneId.of("Asia/Tomsk"),
                new BigDecimal("100"), new BigDecimal("40.375"), BigDecimal.ZERO, BigDecimal.ZERO,
                new BigDecimal("40.375"), false, OwnerActivity.Status.INACTIVE, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, START, null, host, false, false,
                BackgroundPlan.Sample.empty(new BigDecimal("40.375")), null);
        assertThat(status.nextBackgroundAt()).isEqualTo(START.plusSeconds(16 * 3600 + 45 * 60));
    }

    @Test
    void extraReserveIsFixedAcrossBackgroundSpendingAndExpiresAfterInactivity() {
        var now = START.plusSeconds(3600);
        var controller = at(now, "100");
        activity.recordRequest(now);
        var first = controller.status();
        assertThat(first.ownerReserveUsd()).isEqualByComparingTo("40.5");
        assertThat(first.extraOwnerReserveUsd()).isEqualByComparingTo("25.5");
        assertThat(first.backgroundAvailableUsd()).isEqualByComparingTo("59.5");
        var work = at(now.plusSeconds(60), "100");
        work.reserve(owner.asBackground(), MINI, true, 10, 0).settle(new TokenUsage(100_000, 10));
        activity.recordRequest(now.plusSeconds(1200));
        var renewed = at(now.plusSeconds(1801), "100").status();
        assertThat(renewed.extraOwnerReserveUsd()).isEqualByComparingTo("25.5");
        assertThat(renewed.extraReserveUntil()).isEqualTo(now.plusSeconds(3000));
        assertThat(renewed.getText()).contains("вне расписания");
        var expired = at(now.plusSeconds(3000), "100").status();
        assertThat(expired.ownerReserveUsd()).isEqualByComparingTo("15");
        assertThat(expired.extraOwnerReserveUsd()).isZero();
        activity.recordRequest(START.plusSeconds(16 * 3600));
        assertThat(at(START.plusSeconds(16 * 3600), "100").status().extraReserveUntil()).isNull();
    }

    @Test
    void ownerCanUseProtectedMoneyAndOnlyTheRemainingUnreservedAmountIsBoosted() {
        var now = START.plusSeconds(3600);
        var controller = at(now, "35");
        controller.reserve(owner, ASTRA, true, 100, 0).settle(new TokenUsage(300_000, 100_000));
        activity.recordRequest(now.plusSeconds(1));
        var next = at(now.plusSeconds(2), "35");
        // $10.80 already spent by owner. 30% of $24.20 = $7.26.
        assertThat(next.status().ownerReserveUsd()).isEqualByComparingTo("7.26");
        var priority = next.reserve(owner, MINI, true, 100, 0);
        assertThat(next.status().ownerBusy()).isTrue();
        assertThatThrownBy(() -> next.reserve(owner.asBackground(), MINI, true, 100, 0))
                .isInstanceOfSatisfying(ContractException.class, e ->
                        assertThat(e.getError().getCode()).isEqualTo(ErrorCode.RATE_LIMITED));
        priority.settle(new TokenUsage(10_000, 100));
        assertThat(next.status().ownerReserveUsd()).isEqualByComparingTo("7.25844");
        assertThat(next.status().backgroundAvailableUsd()).isEqualByComparingTo("16.94");
    }

    private void snapshot(Instant at, Instant reset, int weeklyLeft) {
        Instant shortReset = reset.minusSeconds(61 * 3600);
        db.update("""
                INSERT INTO codex_limit_samples (observed_at, five_hour_used, five_hour_reset, weekly_used, weekly_reset)
                VALUES (?, 0, ?, ?, ?)
                """, Timestamp.from(at), Timestamp.from(shortReset), 100 - weeklyLeft, Timestamp.from(reset));
        when(monitor.current()).thenReturn(new SubscriptionLimits(SubscriptionLimits.State.CURRENT, "Asia/Tomsk",
                new SubscriptionLimits.Sample(at, "plus", new SubscriptionLimits.Window(0, shortReset),
                        new SubscriptionLimits.Window(100 - weeklyLeft, reset), false), null));
    }

    private BudgetController withSpend(Instant now, String daily, String spent) {
        var controller = at(now, daily);
        controller.observeChatRoutes(ASTRA, SOL);
        snapshot(now, now.plusSeconds(66 * 3600), 55);
        var day = controller.status().day();
        db.update("INSERT INTO llm_budget_days(budget_day,limit_usd) VALUES (?,?)", day, new BigDecimal(daily));
        db.update("""
                INSERT INTO llm_budget_calls(id, budget_day, task_id, workload, model, operation, started_at,
                    finished_at, state, maximum_usd, cost_usd)
                VALUES (?, ?, ?, 'BACKGROUND', ?, 'CHAT', ?, ?, 'SETTLED', ?, ?)
                """, UUID.randomUUID(), day, UUID.randomUUID(), MINI, Timestamp.from(START),
                Timestamp.from(START.plusSeconds(10)), new BigDecimal(spent), new BigDecimal(spent));
        return controller;
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_PLAN_ROUTING_SMOKE", matches = "true")
    void liveSubscriptionRoutesTwoSyntheticRequestsWithoutMemoryOrTools() {
        String key = System.getenv("LITELLM_API_KEY");
        assertThat(key != null && !key.isBlank()).as("LITELLM_API_KEY must be configured").isTrue();
        var client = new LiteLlmClient(new ObjectMapper(), "http://127.0.0.1:4000", key, 1536,
                TaskTelemetry.local(), at(START.plusSeconds(44_000), "35"));
        var info = new com.aiassistant.gateway.ModelInfoService(client, "assistant-chat",
                "assistant-embedding-local", "").current();
        assertThat(info.model()).contains("GPT-6.3 Astra", "GPT-6.2 Sol");
        for (var purpose : List.of(Purpose.DEVELOPMENT, Purpose.ARCHITECTURE)) {
            var execution = new ExecutionContext(owner.getOwnerId(), owner.getConversationId(), UUID.randomUUID(),
                    owner.getTraceId(), owner.getWorkspaceId(), ".", Instant.now().plusSeconds(90));
            var prompt = new Message(Role.USER, "Reply with only ROUTE_OK.", List.of(), null);
            var answer = client.chat(new ChatRequest("assistant-chat", List.of(prompt), List.of(), 1024, purpose),
                    execution);
            assertThat(answer.getMessage().getContent()).contains("ROUTE_OK");
            assertThat(db.queryForObject("""
                    SELECT model FROM llm_budget_calls WHERE task_id = ? AND state = 'SETTLED'
                        AND cost_usd > 0 AND cost_usd <= maximum_usd AND routing_reason = ?
                    """, String.class, execution.getTaskId(), purpose.name()))
                    .isEqualTo(purpose == Purpose.DEVELOPMENT ? SOL : ASTRA);
        }
    }

    @Test
    void routesAtEightPercentWithRealLedgerAndSharesThePlanAcrossModels() throws Exception {
        Instant now = START.plusSeconds(85_000);
        var controller = withSpend(now, "35", "24.9872");
        var background = owner.asBackground();
        var status = controller.status();
        assertThat(status.getBackgroundPercent()).isEqualByComparingTo("8");
        assertThat(status.allowsPlan(Purpose.DEVELOPMENT)).isTrue();
        assertThat(status.allowsPlan(Purpose.ARCHITECTURE)).isFalse();
        assertThatThrownBy(() -> controller.reservePlan(background, Purpose.REVIEW, 420, 100))
                .isInstanceOf(ContractException.class);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var received = new ArrayList<String>();
        server.createContext("/", exchange -> {
            try (exchange) {
                boolean get = exchange.getRequestMethod().equals("GET");
                if (!get) received.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                String json = get ? """
                        {"data":[{"model_name":"chat","litellm_params":{"model":"chatgpt_plan/gpt-6.3-astra"}},
                                 {"model_name":"assistant-sol","litellm_params":{"model":"chatgpt_plan/gpt-6.2-sol"}}]}
                        """ : """
                        {"model":"gpt-6.2-sol","choices":[{"finish_reason":"stop",
                            "message":{"role":"assistant","content":"ok"}}],
                            "usage":{"prompt_tokens":100,"completion_tokens":10}}
                        """;
                byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var gateway = new LiteLlmClient(new ObjectMapper(), "http://127.0.0.1:" + server.getAddress().getPort(),
                    "", 1536, TaskTelemetry.local(), controller);
            var request = new ChatRequest("chat", List.of(new Message(Role.USER, "compare", List.of(), null)),
                    List.of(), 100, Purpose.ANALYSIS);
            gateway.chat(request, background);
            assertThat(received).singleElement().asString().contains("assistant-sol", "GPT-6.2 Sol");
            var audit = db.queryForMap("SELECT * FROM llm_budget_calls WHERE model=?", SOL);
            assertThat(audit.get("routing_reason")).isEqualTo("ANALYSIS_BELOW_10_PERCENT");
            assertThat((BigDecimal) audit.get("estimated_usd")).isPositive();
            assertThat((BigDecimal) audit.get("cost_usd")).isEqualByComparingTo("0.0003");
            assertThat((BigDecimal) audit.get("maximum_usd")).isEqualByComparingTo("1.96");
            assertThat(controller.status().subscription().state()).isEqualTo(SubscriptionPace.State.NEED_SAMPLE);
            assertThatThrownBy(() -> gateway.chat(request, background)).isInstanceOf(ContractException.class);
            assertThat(received).hasSize(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void lowQuotaDefersRequiredAstraAndStopsAllBackgroundButNeverOwner() {
        Instant now = START.plusSeconds(85_000);
        var controller = withSpend(now, "1000", "765");
        var background = owner.asBackground();
        assertThat(controller.status().getRoutingMode()).isEqualTo(PlanRouting.Mode.NORMAL);
        var astra = controller.reservePlan(background, Purpose.ANALYSIS, 300, 400);
        assertThat(astra.model()).isEqualTo(ASTRA);
        astra.rejected();
        db.update("UPDATE llm_budget_calls SET maximum_usd=766,cost_usd=766 WHERE model=?", MINI);
        assertThatThrownBy(() -> controller.reservePlan(background, Purpose.ARCHITECTURE, 300, 400))
                .isInstanceOf(ContractException.class);
        assertThat(controller.status().getRoutingMode()).isEqualTo(PlanRouting.Mode.SOL_ONLY);
        db.update("UPDATE llm_budget_calls SET maximum_usd=825,cost_usd=825 WHERE model=?", MINI);
        assertThat(controller.backgroundPause().reason()).isEqualTo(BudgetStatus.PauseReason.BELOW_3_PERCENT);
        assertThatThrownBy(() -> controller.reservePlan(background, Purpose.GENERAL, 300, 400))
                .isInstanceOf(ContractException.class);
        assertThatThrownBy(() -> controller.reserve(background, ModelTariff.LOCAL_EMBEDDING.route(), false, 0, 1))
                .isInstanceOf(ContractException.class);
        var notice = controller.claimBudgetNotice();
        assertThat(notice.day()).isEqualTo(controller.status().day());
        assertThat(controller.claimBudgetNotice()).isNull();
        controller.budgetNoticeSent(notice);
        assertThat(at(now.plusSeconds(90), "1000").claimBudgetNotice()).isNull();
        var personal = controller.reservePlan(owner, Purpose.REVIEW, 300, 400);
        assertThat(personal.model()).isEqualTo(ASTRA);
        personal.rejected();
        var compaction = controller.reservePlan(owner, Purpose.COMPACTION, 300, 400);
        assertThat(compaction.sol()).isTrue();
        compaction.rejected();
    }

    @Test
    void aTemporaryHoldCannotTriggerAStopMessageAndUnderfundedSolDoesNotStart() {
        Instant now = START.plusSeconds(85_000);
        var controller = withSpend(now, "35", "24.9872");
        var background = owner.asBackground();
        var pending = controller.reservePlan(background, Purpose.DEVELOPMENT, 400, 1024);
        assertThat(controller.backgroundPause().reason()).isEqualTo(BudgetStatus.PauseReason.ACTIVE_HOLD);
        assertThat(controller.claimBudgetNotice()).isNull();
        pending.rejected();
        assertThat(controller.status().getRoutingMode()).isEqualTo(PlanRouting.Mode.SOL_ONLY);
        assertThat(controller.backgroundPause()).isNull();
        // $1.75 is above 3% of $27.16 but below the $1.96 reservation.
        db.update("UPDATE llm_budget_calls SET maximum_usd=25.41,cost_usd=25.41 WHERE model=?", MINI);
        assertThatThrownBy(() -> controller.reservePlan(background, Purpose.DEVELOPMENT, 400, 1024))
                .isInstanceOfSatisfying(ContractException.class, e -> {
                    assertThat(e.getError().getCode()).isEqualTo(ErrorCode.BUDGET_EXCEEDED);
                    assertThat(e.getError().isRetryable()).isTrue();
                });
        var status = controller.status();
        assertThat(status.getRoutingMode()).isEqualTo(PlanRouting.Mode.SOL_ONLY);
        assertThat(status.getBackgroundPause().recheckAt()).isEqualTo(status.resetsAt());
        assertThat(status.getText()).contains("6.44%", "Недостаточно резерва для Sol", "$1.75", "$1.96")
                .doesNotContain("менее 3%", "только Sol");
        var notice = controller.claimBudgetNotice();
        assertThat(notice.reason()).isEqualTo(BudgetStatus.PauseReason.SOL_RESERVE);
        assertThat(controller.claimBudgetNotice()).isNull();
        var restarted = at(now.plusSeconds(60), "35");
        assertThat(restarted.claimBudgetNotice()).isEqualTo(notice);
        restarted.budgetNoticeSent(notice);
        assertThat(at(now.plusSeconds(121), "35").claimBudgetNotice()).isNull();
        db.update("UPDATE llm_budget_calls SET maximum_usd=26.5,cost_usd=26.5 WHERE model=?", MINI);
        assertThat(restarted.claimBudgetNotice().reason()).isEqualTo(BudgetStatus.PauseReason.BELOW_3_PERCENT);
    }

    @Test
    void expiredHoldIsNotRefundedAndOnlyOneWorkerCanClaimThePause() throws Exception {
        var now = START.plusSeconds(85_000);
        var controller = withSpend(now, "35", "24.9872");
        controller.reservePlan(owner.asBackground(), Purpose.GENERAL, 400, 100);
        assertThat(controller.claimBudgetNotice()).isNull();
        db.update("UPDATE llm_budget_calls SET task_deadline=? WHERE state='HELD'", Timestamp.from(now));
        assertThat(controller.status().heldUsd()).isEqualByComparingTo("1.96");
        assertThat(controller.status().backgroundAvailableUsd()).isEqualByComparingTo("0.2128");
        var start = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var claims = new ArrayList<Future<BudgetController.BudgetNotice>>();
            for (int i = 0; i < 5; i++) {
                var instance = at(now, "35");
                claims.add(pool.submit(() -> {
                    start.await();
                    return instance.claimBudgetNotice();
                }));
            }
            start.countDown();
            int notices = 0;
            for (var claim : claims) {
                var notice = claim.get(10, TimeUnit.SECONDS);
                if (notice == null) continue;
                assertThat(notice.reason()).isEqualTo(BudgetStatus.PauseReason.BELOW_3_PERCENT);
                notices++;
            }
            assertThat(notices).isEqualTo(1);
        }
    }

    @Test
    void exactlyThreePercentUsesTheCashReasonAndLowDailyLimitCanPauseEvenInNormalMode() {
        var now = START.plusSeconds(85_000);
        var controller = withSpend(now, "35", "26.3452");
        assertThat(controller.status().getBackgroundPercent()).isEqualByComparingTo("3");
        assertThat(controller.backgroundPause().reason()).isEqualTo(BudgetStatus.PauseReason.SOL_RESERVE);
        var tomorrow = at(now.plusSeconds(86400), "9");
        tomorrow.observeChatRoutes(ASTRA, SOL);
        assertThat(tomorrow.status().getRoutingMode()).isEqualTo(PlanRouting.Mode.NORMAL);
        assertThat(tomorrow.backgroundPause().reason()).isEqualTo(BudgetStatus.PauseReason.SOL_RESERVE);
        assertThat(tomorrow.claimBudgetNotice().text()).contains("$1.16", "$1.96").doesNotContain("менее 3%");
    }

    @Test
    void theLastSolHoldStillLeavesAnEntireAstraCallForOwnerEvenAfterSmallPersonalSpend() {
        var now = START.plusSeconds(85_000);
        var controller = withSpend(now, "35", "25.20");
        var before = controller.status();
        assertThat(before.ownerReserveUsd()).isEqualByComparingTo("7.84");
        assertThat(before.backgroundAvailableUsd()).isEqualByComparingTo("1.96");
        assertThat(before.isSolBackgroundAllowed()).isTrue();
        var sol = controller.reservePlan(owner.asBackground(), Purpose.GENERAL, 400, 100);
        assertThat(controller.status().availableUsd()).isEqualByComparingTo("7.84");
        var astra = controller.reservePlan(owner, Purpose.ARCHITECTURE, 400, 100);
        assertThat(astra.maximum()).isEqualByComparingTo("7.84");
        assertThat(controller.status().availableUsd()).isZero();
        astra.settle(new TokenUsage(1000, 100));
        sol.rejected();
        var after = controller.status();
        assertThat(after.ownerReserveUsd()).isEqualByComparingTo("7.84");
        assertThat(after.backgroundAvailableUsd()).isEqualByComparingTo("1.948");
        assertThat(after.getBackgroundPause().reason()).isEqualTo(BudgetStatus.PauseReason.SOL_RESERVE);
        controller.reservePlan(owner, Purpose.REVIEW, 400, 100).rejected();
    }

    @Test
    void reserveIsCappedByRealMoneyAndDoesNotApplyToMiniOrLegacyProfiles() {
        var controller = at(START, "5");
        controller.observeChatRoutes(ASTRA, SOL);
        assertThat(controller.status().ownerReserveUsd()).isEqualByComparingTo("5");
        assertThat(controller.status().backgroundAvailableUsd()).isZero();
        assertThat(controller.status().getText()).contains("сейчас не хватает");
        assertThatThrownBy(() -> controller.reservePlan(owner, Purpose.ARCHITECTURE, 400, 100))
                .isInstanceOf(ContractException.class).hasMessageContaining("$7.84");
        controller.reservePlan(owner, Purpose.GENERAL, 400, 100).rejected();
        controller.observeChatRoutes(MINI, "");
        assertThat(controller.status().ownerReserveUsd()).isEqualByComparingTo("0.75");
        controller.observeChatRoutes(ASTRA, "");
        assertThat(controller.status().ownerReserveUsd()).isEqualByComparingTo("0.75");
        assertThat(controller.backgroundPause()).isNull();
    }

    @Test
    void extraReserveUsesOnlyUnprotectedCashAndSolCanResumeBeforeMidnight() {
        var now = START.plusSeconds(3600);
        var controller = withSpend(now, "35", "0");
        activity.recordRequest(now);
        assertThat(controller.status().extraOwnerReserveUsd()).isEqualByComparingTo("8.148");
        assertThat(controller.status().backgroundAvailableUsd()).isEqualByComparingTo("19.012");
        db.update("UPDATE llm_budget_calls SET maximum_usd=24.66,cost_usd=24.66 WHERE model=?", MINI);
        var pause = controller.backgroundPause();
        assertThat(pause.reason()).isEqualTo(BudgetStatus.PauseReason.SOL_RESERVE);
        assertThat(pause.recheckAt()).isEqualTo(now.plusSeconds(1800));
        var later = at(pause.recheckAt(), "35");
        later.observeChatRoutes(ASTRA, SOL);
        assertThat(later.backgroundPause()).isNull();
        assertThat(later.status().backgroundAvailableUsd()).isEqualByComparingTo("2.5");
    }

    @Test
    void calibrationUsesLast24EligibleMeasurementsOnly() {
        db.update("INSERT INTO llm_budget_days VALUES (current_date, 1000)");
        // The newest six calls are ineligible. Only the 24 preceding calls should contribute.
        db.update("""
                WITH data AS (
                    SELECT i, gen_random_uuid() AS id FROM generate_series(1, 60) AS i
                ), ledger AS (
                    INSERT INTO llm_budget_calls(id, budget_day, task_id, workload, model, operation, started_at,
                        finished_at, state, maximum_usd, cost_usd, input_tokens, cached_tokens)
                    SELECT id, current_date, gen_random_uuid(), 'OWNER', ?, CASE WHEN i=58 THEN 'EMBED' ELSE 'CHAT' END,
                        now(), now() + i * interval '1 second', CASE WHEN i=59 THEN 'UNKNOWN' ELSE 'SETTLED' END,
                        1, CASE WHEN i<>59 THEN 0 END,
                        CASE WHEN i=60 THEN 9000 WHEN i BETWEEN 31 AND 54 THEN 1100 ELSE 800 END, 700
                    FROM data RETURNING id
                )
                INSERT INTO context_measurements(call_id, purpose, cache_read_reported, jtokkit_input, calibration_profile)
                SELECT id, CASE WHEN i=57 THEN 'COMPACTION' ELSE 'GENERAL' END, true,
                    CASE WHEN i=56 THEN NULL WHEN i=55 THEN 0 ELSE 1000 END, 'v2/a'
                FROM data JOIN ledger USING (id)
                """, SOL);
        var estimator = new TokenCalibration(db);
        assertThat(estimator.forModel(SOL, "v2/a").samples()).isEqualTo(24);
        assertThat(estimator.forModel(SOL, "v2/a").offsetTokens()).isEqualTo(100);
        assertThat(estimator.forModel(SOL, "v2/b").samples()).isZero();
        assertThat(estimator.forModel(ASTRA, "v2/a").samples()).isZero();
        db.update("UPDATE context_measurements SET calibration_profile = NULL");
        assertThat(estimator.forModel(SOL, "v2/a").samples()).isZero();
    }

    @Test
    void subscriptionReserveAppliesToSolTooAndDoesNotAffectTheOwner() {
        Instant now = START.plusSeconds(44_000);
        snapshot(now, now.plusSeconds(66 * 3600), 15);
        var controller = at(now, "35");
        assertThatThrownBy(() -> controller.reservePlan(owner.asBackground(), Purpose.DEVELOPMENT, 300, 10))
                .isInstanceOfSatisfying(ContractException.class,
                        ex -> assertThat(ex.getError().getCode()).isEqualTo(ErrorCode.RATE_LIMITED));
        assertThatThrownBy(() -> controller.reservePlan(owner, Purpose.REVIEW, 65_537, 10))
                .isInstanceOf(ContractException.class);
        assertThatThrownBy(() -> controller.reservePlan(owner, Purpose.DEVELOPMENT, 131_073, 10))
                .isInstanceOf(ContractException.class);
        controller.reservePlan(owner, Purpose.DEVELOPMENT, 131_072, 10).rejected();
    }

    @Test
    void protectsOwnerDuringMonitorFailureAndLowQuotaWithoutBlockingOtherRoutes() {
        Instant now = START.plusSeconds(43200);
        var controller = at(now, "100");
        var background = owner.asBackground();
        assertThatThrownBy(() -> controller.reserve(background, ASTRA, true, 10, 0))
                .isInstanceOf(ContractException.class);
        snapshot(now, now.plusSeconds(66 * 3600), 15);
        assertThat(controller.status().isAstraBackgroundAllowed()).isFalse();
        assertThat(controller.status().getText()).contains("резерв владельца", "неделя");
        assertThatThrownBy(() -> controller.reserve(background, ASTRA, true, 10, 0))
                .isInstanceOfSatisfying(ContractException.class, e -> {
                    assertThat(e.getError().getCode()).isEqualTo(ErrorCode.RATE_LIMITED);
                    assertThat(e.getError().isRetryable()).isTrue();
                });
        assertThat(db.queryForObject("SELECT count(*) FROM llm_budget_calls", Long.class)).isZero();
        clearInvocations(monitor);
        controller.reserve(owner, ASTRA, true, 10, 0).rejected();
        controller.reserve(background, MINI, true, 10, 0).rejected();
        controller.reserve(background, "hosted_vllm/assistant-embedding-qwen3:4b-local", false, 0, 1).rejected();
        verifyNoInteractions(monitor);
    }

    @Test
    void smoothsOnlyFreshComparablePairsOfOneModelAcrossRestarts() {
        var now = START.plusSeconds(5 * 3600);
        var day = at(now,"35").status().day();
        var reset = now.plusSeconds(66 * 3600);
        var shortReset = now.plusSeconds(4 * 3600);
        db.update("INSERT INTO llm_budget_days(budget_day,limit_usd) VALUES(?,35)",day);
        String call = """
                INSERT INTO llm_budget_calls(id,budget_day,task_id,workload,model,operation,started_at,
                    finished_at,state,maximum_usd,cost_usd)
                VALUES(gen_random_uuid(),?,gen_random_uuid(),?,?,'CHAT',?,?,'SETTLED',1.96,0.026)
                """;
        int used = 0;
        for (int i = 0; i < 11; i++) {
            Instant start = now.minusSeconds((10-i)*180+20);
            db.update(call,day,"BACKGROUND",i==0 ? ASTRA : SOL,Timestamp.from(start),Timestamp.from(start.plusSeconds(5)));
            if (i==4) db.update(call,day,"OWNER",ASTRA,Timestamp.from(start.plusSeconds(7)),Timestamp.from(start.plusSeconds(9)));
            // Exclude the other model, stale reading, different plan, reset and overlapping owner.
            for (boolean after : new boolean[]{false,true}) {
                if (after && (i==7 || i==10)) used++;
                var time = after ? start.plusSeconds(20) : start.minusSeconds(i==1 ? 31 : 1);
                var week = i==3 && !after ? reset.minusSeconds(300) : reset;
                db.update("""
                        INSERT INTO codex_limit_samples(observed_at,plan,five_hour_used,five_hour_reset,weekly_used,weekly_reset)
                        VALUES(?,?,0,?,?,?)
                        """,Timestamp.from(time),i==2 ? "another" : "plus",Timestamp.from(shortReset),used,Timestamp.from(week));
            }
        }
        var sample = new SubscriptionLimits.Sample(now,"plus",new SubscriptionLimits.Window(0,shortReset),
                new SubscriptionLimits.Window(used,reset),false);
        var limits = new SubscriptionLimits(SubscriptionLimits.State.CURRENT,"Asia/Tomsk",sample,null);
        var pace = new SubscriptionPacer(db,15,Duration.ofMinutes(1)).assess(limits,now);
        assertThat(pace.weeklyTrend()).isEqualTo(new SubscriptionPace.Trend(6,2));
        assertThat(pace.fiveHourTrend()).isEqualTo(new SubscriptionPace.Trend(7,0));
        assertThat(pace.intervalSeconds()).isEqualTo(Math.ceilDiv((66L*3600+20)*2,6*84));
        var restarted = new SubscriptionPacer(db,15,Duration.ofMinutes(1));
        assertThat(restarted.assess(limits,now.plusSeconds(10))).isEqualTo(pace);
        // A late observation (e.g. after wake) cannot shorten the last measured drop.
        db.update("UPDATE codex_limit_samples SET observed_at=? WHERE observed_at=?",
                Timestamp.from(now.plusSeconds(180)),Timestamp.from(now));
        var late = new SubscriptionLimits.Sample(now.plusSeconds(180),"plus",sample.fiveHour(),sample.weekly(),false);
        var fallback = restarted.assess(new SubscriptionLimits(SubscriptionLimits.State.CURRENT,"Asia/Tomsk",late,null),
                late.observedAt());
        assertThat(fallback.weeklyTrend()).isNull();
        assertThat(fallback.intervalSeconds()).isEqualTo(Math.ceilDiv(66L*3600+20,84));
    }

    @Test
    void sharedHistoryRequiresNewObservationAndCarriesMeasuredPressureAcrossMidnight() {
        Instant now = START.plusSeconds(86380);
        var reset = now.plusSeconds(66 * 3600);
        snapshot(now.minusSeconds(1), reset, 19);
        var controller = at(now, "100");
        var background = owner.asBackground();
        assertThat(controller.status().isAstraBackgroundAllowed()).isTrue();
        var hold = controller.reserve(background, ASTRA, true, 100, 0);
        assertThat(at(now, "100").status().subscription().state()).isEqualTo(SubscriptionPace.State.IN_FLIGHT);
        hold.settle(new TokenUsage(1000, 10));
        assertThat(controller.status().subscription().state()).isEqualTo(SubscriptionPace.State.NEED_SAMPLE);
        snapshot(now.plusSeconds(35), reset, 18);
        var tomorrow = at(now.plusSeconds(35), "100");
        var decision = tomorrow.status();
        assertThat(decision.spentUsd()).isZero();
        assertThat(decision.subscription().retryAt()).isEqualTo(now.plusSeconds(59400));
        assertThatThrownBy(() -> tomorrow.reserve(background, ASTRA, true, 100, 0))
                .isInstanceOfSatisfying(ContractException.class, e ->
                        assertThat(e.getError().getCode()).isEqualTo(ErrorCode.RATE_LIMITED));
        var after = now.plusSeconds(59401);
        snapshot(after, after.plusSeconds(66 * 3600), 100);
        at(after, "100").reserve(background, ASTRA, true, 100, 0).rejected();
    }

    @Test
    void newerReadingOnAnotherWorkerSupersedesEvenAFreshLocalCache() {
        var now = START.plusSeconds(18 * 3600);
        var reset = now.plusSeconds(66 * 3600);
        snapshot(now.minusSeconds(5), reset, 20);
        var old = monitor.current();
        snapshot(now, reset, 14);
        when(monitor.current()).thenReturn(old);
        var controller = at(now.plusSeconds(1), "100");
        assertThat(controller.status().subscription().state()).isEqualTo(SubscriptionPace.State.NO_DATA);
        assertThatThrownBy(() -> controller.reserve(owner.asBackground(), ASTRA, true, 10, 0))
                .isInstanceOf(ContractException.class);
    }

    @Test
    void queuedOwnerWaitsForOutstandingHoldWithoutLockingOutSettlement() throws Exception {
        var now = START.plusSeconds(18 * 3600);
        snapshot(now, now.plusSeconds(66 * 3600), 55);
        var controller = at(now, "35");
        var hold = controller.reserve(owner.asBackground(), ASTRA, true, 10, 0);
        db.update("INSERT INTO owners (id) VALUES (?)", owner.getOwnerId());
        db.update("INSERT INTO workspaces (id, owner_id, label) VALUES (?, ?, 'test')",
                owner.getWorkspaceId(), owner.getOwnerId());
        db.update("INSERT INTO conversations (id, owner_id, workspace_id, title) VALUES (?, ?, ?, 'test')",
                owner.getConversationId(), owner.getOwnerId(), owner.getWorkspaceId());
        db.update("""
                INSERT INTO tasks (id, owner_id, conversation_id, workspace_id, source, idempotency_key, text, trace_id)
                VALUES (?, ?, ?, ?, 'CLI', 'priority', 'test', ?)
                """, owner.getTaskId(), owner.getOwnerId(), owner.getConversationId(), owner.getWorkspaceId(),
                owner.getTraceId());
        assertThat(controller.status().pendingBackgroundUsd()).isEqualByComparingTo("26.12");
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<BudgetController.Hold> personal = pool.submit(() -> controller.reserve(owner, ASTRA, true, 10, 0));
            try {
                assertThatThrownBy(() -> personal.get(400, TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                assertThatThrownBy(() -> controller.reserve(owner.asBackground(), MINI, true, 10, 0))
                        .isInstanceOf(ContractException.class).hasMessageContaining("владельца");
                hold.settle(new TokenUsage(1000, 100));
                personal.get(5, TimeUnit.SECONDS).rejected();
                assertThat(controller.status().spentUsd()).isEqualByComparingTo("0.012");
            } finally {
                personal.cancel(true);
            }
        }
    }

    @Test
    void oneSharedSubscriptionObservationAdmitsJustOneConcurrentBackgroundGeneration() throws Exception {
        var now = START.plusSeconds(43200);
        snapshot(now, now.plusSeconds(66 * 3600), 19);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var requests = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < 6; i++) {
                var instance = at(now, "1000");
                var purpose = i % 2 == 0 ? Purpose.ARCHITECTURE : Purpose.DEVELOPMENT;
                requests.add(pool.submit(() -> {
                    start.await();
                    try {
                        instance.reservePlan(owner.asBackground(), purpose, 512, 1024).settle(new TokenUsage(100, 10));
                        return true;
                    } catch (ContractException denied) {
                        assertThat(denied.getError().getCode()).isEqualTo(ErrorCode.RATE_LIMITED);
                        return false;
                    }
                }));
            }
            start.countDown();
            int admitted = 0;
            for (var request : requests) if (request.get(15, TimeUnit.SECONDS)) admitted++;
            assertThat(admitted).isOne();
        }
    }

    @Test
    void onlyOneOfTwelveParallelReservationsFitsEvenAcrossInstances() throws Exception {
        var first = at(START, "26.12");
        var second = at(START, "26.12");
        var start = new CountDownLatch(1);
        var admitted = new ArrayList<BudgetController.Hold>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var requests = new ArrayList<Future<BudgetController.Hold>>();
            for (int i = 0; i < 12; i++) {
                var instance = i % 2 == 0 ? first : second;
                requests.add(pool.submit(() -> {
                    start.await();
                    try {
                        return instance.reserve(owner, ASTRA, true, 1024, 0);
                    } catch (ContractException denied) {
                        assertThat(denied.getError().getCode()).isEqualTo(ErrorCode.BUDGET_EXCEEDED);
                        return null;
                    }
                }));
            }
            start.countDown();
            for (var request : requests) {
                var hold = request.get(20, TimeUnit.SECONDS);
                if (hold != null) admitted.add(hold);
            }
        }
        assertThat(admitted).hasSize(1);
        assertThat(second.status().availableUsd()).isZero();
        assertThat(second.status().heldUsd()).isEqualByComparingTo("26.12");
        var only = admitted.getFirst();
        only.settle(new TokenUsage(1000, 100));
        assertThatThrownBy(only::rejected).isInstanceOf(IllegalStateException.class);
        assertThat(first.status().availableUsd()).isEqualByComparingTo("26.108");
    }

    @Test
    void preservesHoldsOnAmbiguousFailureAndChargesTheOriginalDayAcrossMidnightAndRollback() {
        var today = at(START.plusSeconds(86399), "60");
        var tomorrow = at(START.plusSeconds(86400), "35");
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            today.reserve(owner, ASTRA, true, 16, 0).close();
            tx.setRollbackOnly();
        });
        var hold = today.reserve(owner, ASTRA, true, 16, 0);
        assertThat(at(START, "1000").status().availableUsd()).isEqualByComparingTo("7.76");
        assertThat(tomorrow.status().availableUsd()).isEqualByComparingTo("35");
        hold.settle(new TokenUsage(100, 10));
        assertThat(today.status().spentUsd()).isEqualByComparingTo("0.0012");
        assertThat(today.status().unknownUsd()).isEqualByComparingTo("26.12");
        assertThat(tomorrow.status().spentUsd()).isZero();
    }

    @Test
    void delaysBackgroundCallsButAllowsOwnerAndResumesWhenTimeHasPassed() {
        var initial = at(START, "1");
        var background = owner.asBackground();
        initial.reserve(background, MINI, true, 1000, 0).settle(new TokenUsage(10_000, 1000));
        assertThat(initial.status().backgroundCommittedUsd()).isEqualByComparingTo("0.0021");
        assertThatThrownBy(() -> initial.reserve(background, MINI, true, 1000, 0))
                .isInstanceOfSatisfying(ContractException.class, ex ->
                        assertThat(ex.getError().getCode()).isEqualTo(ErrorCode.RATE_LIMITED));
        initial.reserve(owner, MINI, true, 1000, 0).settle(new TokenUsage(100, 10));
        var next = at(initial.status().nextBackgroundAt(), "1");
        next.reserve(background, MINI, true, 1000, 0).rejected();
        assertThat(next.status().heldUsd()).isZero();
    }

    @Test
    void chargesReportedOverrunAndFreezesFurtherCallsForThatDay() {
        var today = at(START, "10");
        var hold = today.reserve(owner, MINI, true, 10, 0);
        assertThatThrownBy(() -> hold.settle(new TokenUsage(500_000, 10))).isInstanceOf(ContractException.class);
        assertThat(today.status().spentUsd()).isEqualByComparingTo("0.075006");
        assertThat(today.status().blocked()).isTrue();
        assertThat(today.backgroundPause().reason()).isEqualTo(BudgetStatus.PauseReason.TARIFF_OVERRUN);
        assertThat(today.claimBudgetNotice()).isNull();
        assertThatThrownBy(() -> today.reserve(owner, MINI, true, 10, 0)).isInstanceOf(ContractException.class);
        assertThat(at(START.plusSeconds(86400), "10").status().blocked()).isFalse();
    }

    @Test
    void blocksBeforeHttpAndKeepsMissingUsageAtTheFullMaximum() throws Exception {
        var controller = at(START.plusSeconds(3600), "30");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var posted = new AtomicInteger();
        server.createContext("/", exchange -> {
            try (exchange) {
                String json;
                if (exchange.getRequestMethod().equals("GET")) {
                    json = """
                            {"data":[{"model_name":"chat","litellm_params":{"model":"chatgpt_plan/gpt-6.3-astra"}}]}
                            """;
                } else {
                    posted.incrementAndGet();
                    json = """
                            {"model":"chat","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"ok"}}]}
                            """;
                }
                byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var gateway = new LiteLlmClient(new ObjectMapper(), "http://127.0.0.1:" + server.getAddress().getPort(),
                    "", 1536, TaskTelemetry.local(), controller);
            var chat = new ChatRequest("chat", List.of(new Message(Role.USER, "test", List.of(), null)), List.of(), 10);
            // $25.50 is available to background work. The owner can still use the full $30.
            assertThatThrownBy(() -> gateway.chat(chat, owner.asBackground()))
                    .isInstanceOfSatisfying(ContractException.class, ex ->
                            assertThat(ex.getError().getCode()).isEqualTo(ErrorCode.BUDGET_EXCEEDED));
            assertThat(posted).hasValue(0);
            gateway.chat(chat, owner);
            assertThat(controller.status().unknownUsd()).isEqualByComparingTo("26.12");
            assertThatThrownBy(() -> gateway.chat(chat, owner)).isInstanceOf(ContractException.class);
            assertThat(posted).hasValue(1);
        } finally {
            server.stop(0);
        }
    }
}
