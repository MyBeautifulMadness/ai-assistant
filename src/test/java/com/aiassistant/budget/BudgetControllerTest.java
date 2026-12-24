package com.aiassistant.budget;

import com.aiassistant.budget.subscription.SubscriptionLimits;
import com.aiassistant.budget.subscription.SubscriptionMonitor;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.ChatRequest;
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
                BigDecimal.ZERO, START, null, host);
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
                requests.add(pool.submit(() -> {
                    start.await();
                    try {
                        instance.reserve(owner.asBackground(), ASTRA, true, 1024, 0).settle(new TokenUsage(100, 10));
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
