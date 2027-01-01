package com.aiassistant.budget;

import com.aiassistant.budget.subscription.SubscriptionLimits;
import com.aiassistant.budget.subscription.SubscriptionMonitor;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.TokenUsage;
import com.aiassistant.contracts.llm.ChatRequest.Purpose;
import com.aiassistant.contracts.memory.ContextBreakdown;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

import static com.aiassistant.contracts.common.ExecutionContext.Workload.BACKGROUND;

@Service
public class BudgetController {
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final BigDecimal configuredLimit;
    private final Clock clock;
    private final OwnerActivity activity;
    private final SubscriptionMonitor monitor;
    private final SubscriptionPacer pacer;
    private volatile Boolean dualPlan;

    @Autowired
    public BudgetController(JdbcTemplate db, PlatformTransactionManager transactions,
            @Value("${assistant.budget.daily-usd}") BigDecimal limit,
            @Value("${assistant.budget.zone}") String zone,
            OwnerActivity activity, SubscriptionMonitor monitor, SubscriptionPacer pacer) {
        this(db, transactions, limit, Clock.system(ZoneId.of(zone)), activity, monitor, pacer);
    }

    BudgetController(JdbcTemplate db, PlatformTransactionManager transactions, BigDecimal limit, Clock clock,
            OwnerActivity activity, SubscriptionMonitor monitor, SubscriptionPacer pacer) {
        if (limit.signum() <= 0) throw new IllegalArgumentException("Daily budget must be positive");
        this.db = db;
        this.configuredLimit = limit;
        this.clock = clock;
        this.activity = activity;
        this.monitor = monitor;
        this.pacer = pacer;
        transaction = new TransactionTemplate(transactions);
        // Embedding calls may originate inside a memory write. Their costs must survive rollback.
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public BudgetStatus status() {
        var limits = monitor.current();
        Instant now = clock.instant();
        var day = LocalDate.ofInstant(now, clock.getZone());
        var insights = BackgroundInsights.load(db, day, now, clock.getZone(), pacer.schedule());
        return status(day, now, limits, dualPlan, insights);
    }

    public BudgetStatus preflight() {
        return currentStatus(monitor.current());
    }

    // Read the same daily ledger and owner reserves without polling subscription limits.
    BudgetStatus ledgerStatus() {
        return currentStatus(null);
    }

    private BudgetStatus currentStatus(SubscriptionLimits limits) {
        Instant now = clock.instant();
        return status(LocalDate.ofInstant(now, clock.getZone()), now, limits, dualPlan, null);
    }

    // Reuse the gateway's existing metadata probe. Never do HTTP under a budget lock.
    public void observeChatRoutes(String primary, String secondary) {
        if (!primary.isEmpty()) dualPlan = PlanRouting.supported(primary, secondary);
    }

    public BudgetStatus.BackgroundPause backgroundPause() {
        return ledgerStatus().getBackgroundPause();
    }

    public Instant nextBudgetCheck(Instant earliest) {
        var state = ledgerStatus();
        if (state.liveHold() || state.ownerBusy() || !state.dualPlan()) return earliest;
        var next = state.nextBackgroundAt();
        // Avoid rounding a 45-second subscription wait up to two 30-second retries.
        // Re-evaluate long waits periodically as the observed quota can change.
        var pace = pacer.assess(monitor.current(), clock.instant());
        if (pace.state() == SubscriptionPace.State.WAIT && pace.retryAt().isAfter(next)) {
            var recheck = earliest.plusSeconds(270);
            if (next.isBefore(recheck)) next = pace.retryAt().isBefore(recheck) ? pace.retryAt() : recheck;
        }
        if (state.extraReserveUntil() != null && state.extraReserveUntil().isBefore(next)) {
            next = state.extraReserveUntil();
        }
        return next.isAfter(earliest) ? next : earliest;
    }

    public record BudgetNotice(LocalDate day, BudgetStatus.PauseReason reason, String text) {}

    public BudgetNotice claimBudgetNotice() {
        var state = ledgerStatus();
        var pause = state.getBackgroundPause();
        if (pause == null || (pause.reason() != BudgetStatus.PauseReason.BELOW_3_PERCENT
                && pause.reason() != BudgetStatus.PauseReason.SOL_RESERVE)) return null;
        var now = state.evaluatedAt();
        int rows = db.update("""
                INSERT INTO llm_budget_notices AS n (budget_day, reason, retry_after) VALUES (?, ?, ?)
                ON CONFLICT (budget_day, reason) DO UPDATE SET retry_after = excluded.retry_after
                WHERE n.sent_at IS NULL AND n.retry_after <= ?
                """, state.day(), pause.reason().name(), Timestamp.from(now.plusSeconds(60)), Timestamp.from(now));
        return rows == 1 ? new BudgetNotice(state.day(), pause.reason(), pause.text()
                + "\nВаши поручения сохраняют приоритет. Подробнее — /budget.") : null;
    }

    public void budgetNoticeSent(BudgetNotice notice) {
        db.update("UPDATE llm_budget_notices SET sent_at = ? WHERE budget_day = ? AND reason = ?",
                Timestamp.from(clock.instant()), notice.day(), notice.reason().name());
    }

    private BudgetStatus status(LocalDate day, Instant now, SubscriptionLimits limits, Boolean dual,
                                BackgroundInsights insights) {
        var owner = activity.status(now);
        Timestamp since = owner.extraSince() == null ? null : Timestamp.from(owner.extraSince());
        var pace = limits == null ? null : pacer.assess(limits, now);
        return db.queryForObject("""
                WITH recent AS MATERIALIZED (
                    SELECT started_at, cost_usd, model FROM llm_budget_calls
                    WHERE budget_day=? AND workload='BACKGROUND' AND state='SETTLED'
                        AND operation='CHAT' AND cost_usd > 0
                    ORDER BY started_at DESC, id DESC LIMIT 24
                )
                SELECT coalesce((SELECT limit_usd FROM llm_budget_days WHERE budget_day = ?), ?) AS daily_limit,
                       coalesce(sum(cost_usd), 0) AS spent,
                       coalesce(sum(maximum_usd) FILTER (WHERE state = 'HELD'), 0) AS held,
                       coalesce(sum(maximum_usd) FILTER (WHERE state = 'UNKNOWN'), 0) AS unknown,
                       coalesce(sum(coalesce(cost_usd, maximum_usd))
                           FILTER (WHERE workload = 'BACKGROUND'), 0) AS background,
                       coalesce(sum(cost_usd) FILTER (WHERE workload='BACKGROUND' AND state='SETTLED'), 0) AS bg_spent,
                       (SELECT count(*) FROM recent) AS samples,
                       (SELECT coalesce(sum(cost_usd),0) FROM recent) AS chat_cost,
                       (SELECT max(started_at) FROM recent) AS last_call,
                       (SELECT avg(cost_usd) FROM recent WHERE model=? HAVING count(*)>=3) AS sol_mean,
                       coalesce(sum(coalesce(cost_usd, maximum_usd))
                           FILTER (WHERE started_at < ?), 0) AS committed_before,
                       coalesce(sum(coalesce(cost_usd, maximum_usd))
                           FILTER (WHERE workload = 'OWNER' AND started_at < ?), 0) AS owner_before,
                       bool_or(workload = 'OWNER' AND state = 'HELD' AND task_deadline > ?) AS owner_held,
                       coalesce(sum(maximum_usd) FILTER (WHERE workload = 'BACKGROUND' AND state = 'HELD'
                                AND task_deadline > ?), 0) AS pending_background,
                       bool_or(state = 'HELD' AND maximum_usd > 0
                                AND (task_deadline IS NULL OR task_deadline > ?)) AS live_hold,
                       bool_or(cost_usd > maximum_usd) AS blocked,
                       bool_or(routing_reason IS NOT NULL) AS routed_today
                FROM llm_budget_calls WHERE budget_day = ?
                """, (rs, row) -> BudgetStatus.calculate(day, clock.getZone(), rs.getBigDecimal("daily_limit"),
                rs.getBigDecimal("spent"), rs.getBigDecimal("held"), rs.getBigDecimal("unknown"),
                rs.getBigDecimal("background"), rs.getBoolean("blocked"),
                new OwnerActivity.Status(owner.busy() || rs.getBoolean("owner_held"), owner.extraSince(), owner.extraUntil()),
                rs.getBigDecimal("committed_before"), rs.getBigDecimal("owner_before"),
                rs.getBigDecimal("pending_background"), now, pace, pacer.schedule(),
                dual != null ? dual : rs.getBoolean("routed_today"), rs.getBoolean("live_hold"),
                new BackgroundPlan.Sample(rs.getBigDecimal("bg_spent"), rs.getLong("samples"),
                        rs.getBigDecimal("chat_cost"), rs.getTimestamp("last_call") == null ? null
                        : rs.getTimestamp("last_call").toInstant(), rs.getBigDecimal("sol_mean")), insights),
                day, day, configuredLimit, ModelTariff.SOL.route(), since, since,
                Timestamp.from(now), Timestamp.from(now), Timestamp.from(now), day);
    }

    public Hold reserve(ExecutionContext context, String model, boolean chat, int outputLimit, int inputs) {
        if (chat ? outputLimit < 1 : inputs < 1) throw new IllegalArgumentException("Invalid request size");
        ModelTariff tariff = ModelTariff.resolve(model, chat);
        return reserve(context, tariff, tariff.maximum(outputLimit, inputs), null, null);
    }

    public Hold reservePlan(ExecutionContext context, Purpose purpose, int requestBytes, int outputLimit) {
        return reservePlan(context, purpose, requestBytes, outputLimit, Math.ceilDiv(requestBytes, 3));
    }

    public Hold reservePlan(ExecutionContext context, Purpose purpose, int requestBytes, int outputLimit, int inputForecast) {
        int maxBytes = purpose == Purpose.DEVELOPMENT ? 131_072 : 65_536;
        if (requestBytes <= 0 || requestBytes > maxBytes || outputLimit <= 0 || inputForecast <= 0) {
            throw new ContractException(new ErrorInfo(ErrorCode.CONTEXT_OVERFLOW,
                    "Запрос превышает лимит текстового маршрута подписки.", false));
        }
        // Display only. The ledger always reserves the tariff's upper bound.
        var estimate = new TokenUsage(inputForecast, Math.min(128_000, outputLimit));
        return reserve(context, PlanRouting.tariff(purpose, null), null, purpose, estimate);
    }

    private Hold reserve(ExecutionContext context, ModelTariff tariff, BigDecimal maximum, Purpose purpose,
            TokenUsage estimate) {
        boolean background = context.workload() == BACKGROUND;
        // Never run the Codex RPC inside the ledger lock or on the owner's generation path.
        SubscriptionLimits limits = background && tariff.subscription() ? monitor.current() : null;
        while (true) {
            Hold hold = attempt(context, tariff, maximum, limits, purpose, estimate);
            if (hold != null) return hold;
            // Only a queued/running owner can wait for a live background hold. Do not retain
            // the ledger lock while the other worker needs to settle its actual bill.
            try {
                Thread.sleep(250);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new ContractException(new ErrorInfo(ErrorCode.INTERRUPTED, "Ожидание бюджета прервано.", false));
            }
        }
    }

    private Hold attempt(ExecutionContext context, ModelTariff requested, BigDecimal legacyMaximum,
            SubscriptionLimits limits, Purpose purpose, TokenUsage estimate) {
        boolean background = context.workload() == BACKGROUND;
        return transaction.execute(tx -> {
            LocalDate day = LocalDate.now(clock);
            db.update("INSERT INTO llm_budget_days (budget_day, limit_usd) VALUES (?, ?) ON CONFLICT DO NOTHING", day, configuredLimit);
            // Read the totals in a separate statement AFTER taking the lock to see concurrent commits.
            db.queryForObject("SELECT budget_day FROM llm_budget_days WHERE budget_day = ? FOR UPDATE",
                    LocalDate.class, day);
            BudgetStatus budget = status(day, clock.instant(), limits, purpose != null ? Boolean.TRUE : dualPlan, null);
            BudgetStatus backgroundBudget = background ? budget : null;
            // Choose AND reserve under the same row lock. Preflight checks can already be stale.
            ModelTariff tariff = purpose == null ? requested : PlanRouting.tariff(purpose, backgroundBudget);
            BigDecimal maximum = purpose == null ? legacyMaximum : tariff.shortRequestReserve();
            String reason = purpose == null ? null : PlanRouting.reason(purpose, backgroundBudget, tariff);
            BigDecimal estimated = estimate == null ? null : tariff.cost(estimate);
            Instant now = clock.instant();
            if (!now.isBefore(context.getDeadline())) {
                throw new ContractException(new ErrorInfo(ErrorCode.DEADLINE_EXCEEDED, "Task deadline exceeded", false));
            }
            if (!now.isBefore(budget.resetsAt())) {
                throw new ContractException(new ErrorInfo(ErrorCode.RATE_LIMITED, "Budget day changed", true));
            }
            if (background && !budget.hostWindow().accepts(now)) {
                throw new ContractException(new ErrorInfo(ErrorCode.RATE_LIMITED,
                        "Фоновый вызов отложен по расписанию ПК до " + budget.nextHostStart(), true));
            }
            if (background && budget.ownerBusy()) {
                throw new ContractException(new ErrorInfo(ErrorCode.RATE_LIMITED,
                        "Фоновый вызов отложен до завершения поручения владельца.", true));
            }
            // Metadata and quota probes may take time. Recheck the project at the last admission
            // boundary and never allow a changed gateway alias to fall back to a paid API route.
            if (Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM project_task_links l WHERE l.task_id=? AND
                        (? OR NOT EXISTS (SELECT 1 FROM project_dispatchable q
                            WHERE q.task_id=l.task_id AND q.status='RUNNING' AND q.owner_id=?)))
                    OR EXISTS (SELECT 1 FROM project_idea_runs r WHERE r.task_id=? AND
                        (? OR NOT EXISTS (SELECT 1 FROM project_idea_dispatchable q
                            WHERE q.task_id=r.task_id AND q.owner_id=?)))
                    """, Boolean.class, context.getTaskId(), purpose == null, context.getOwnerId(),
                    context.getTaskId(), !background || purpose != Purpose.BACKLOG,
                    context.getOwnerId()))) {
                throw new ContractException(new ErrorInfo(ErrorCode.RATE_LIMITED,
                        "Жду действующего разрешения проекта и маршрута подписки.", true));
            }
            BigDecimal available = background ? budget.backgroundAvailableUsd() : budget.availableUsd();
            if (budget.blocked()) throw tariffExceeded();
            if (background) checkBackgroundPause(budget.getBackgroundPause());
            if (background && tariff == ModelTariff.ASTRA && budget.getRoutingMode() == PlanRouting.Mode.SOL_ONLY) {
                throw new ContractException(new ErrorInfo(ErrorCode.BUDGET_EXCEEDED,
                        "Фоновый вызов отложен по остатку квоты. Проверьте /budget.", true));
            }
            if (maximum.compareTo(available) > 0) {
                if (!background && budget.ownerBusy()
                        && maximum.compareTo(available.add(budget.pendingBackgroundUsd())) <= 0) {
                    return null;
                }
                throw new ContractException(new ErrorInfo(ErrorCode.BUDGET_EXCEEDED,
                        "Для вызова нужен резерв $" + maximum.stripTrailingZeros().toPlainString() + ", доступно $"
                                + available.stripTrailingZeros().toPlainString() + ". Проверьте /budget.", false));
            }
            if (background && maximum.signum() > 0 && now.isBefore(budget.nextBackgroundAt())) {
                throw new ContractException(new ErrorInfo(ErrorCode.RATE_LIMITED,
                        "Следующий фоновый вызов доступен с " + budget.nextBackgroundAt(), true));
            }
            if (background && tariff.subscription() && (limits == null || !budget.subscription().ready())) {
                throw new ContractException(new ErrorInfo(ErrorCode.RATE_LIMITED,
                        "Фон · " + (limits == null ? "нет данных о подписке" :
                                budget.subscription().explanation(clock.getZone())), true));
            }
            UUID id = UUID.randomUUID();
            db.update("""
                    INSERT INTO llm_budget_calls
                        (id, budget_day, task_id, workload, model, operation, started_at, state, maximum_usd, task_deadline,
                         routing_reason, estimated_usd)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 'HELD', ?, ?, ?, ?)
                    """, id, day, context.getTaskId(), context.workload().name(), tariff.route(), tariff.operation(),
                    Timestamp.from(now), maximum, Timestamp.from(context.getDeadline()), reason, estimated);
            return new Hold(id, tariff, maximum, reason, estimated);
        });
    }

    public static void checkBackgroundPause(BudgetStatus.BackgroundPause pause) {
        if (pause == null) return;
        var code = pause.reason() == BudgetStatus.PauseReason.ACTIVE_HOLD
                ? ErrorCode.RATE_LIMITED : ErrorCode.BUDGET_EXCEEDED;
        throw new ContractException(new ErrorInfo(code, pause.text(), true));
    }

    private static ContractException tariffExceeded() {
        return new ContractException(new ErrorInfo(ErrorCode.BUDGET_EXCEEDED,
                "Расход превысил максимум тарифа. Вызовы остановлены до обновления бюджета.", false));
    }

    public final class Hold implements AutoCloseable {
        private final UUID id;
        private final ModelTariff tariff;
        private final BigDecimal maximum;
        private final String reason;
        private final BigDecimal estimated;
        private boolean finished;
        private Purpose purpose;
        private ContextBreakdown breakdown;
        private boolean cacheReadReported;
        private boolean cacheWriteReported;

        private Hold(UUID id, ModelTariff tariff, BigDecimal maximum, String reason, BigDecimal estimated) {
            this.id = id;
            this.tariff = tariff;
            this.maximum = maximum;
            this.reason = reason;
            this.estimated = estimated;
        }

        public String model() { return tariff.route(); }
        public boolean sol() { return tariff == ModelTariff.SOL; }
        public String reason() { return reason; }
        public BigDecimal estimated() { return estimated; }

        public BigDecimal maximum() {
            return maximum;
        }

        public void recordChat(Purpose purpose, ContextBreakdown breakdown, boolean cacheReadReported, boolean cacheWriteReported) {
            this.purpose = purpose;
            this.breakdown = breakdown;
            this.cacheReadReported = cacheReadReported;
            this.cacheWriteReported = cacheWriteReported;
        }

        public BigDecimal settle(TokenUsage usage) {
            BigDecimal cost = tariff.cost(usage);
            finish("SETTLED", cost, usage);
            if (cost.compareTo(maximum) > 0) throw tariffExceeded();
            return cost;
        }

        public void rejected() {
            finish("REJECTED", BigDecimal.ZERO, null);
        }

        @Override
        public void close() {
            // Timeouts, broken responses and missing usage may already have incurred a cost.
            if (!finished) finish("UNKNOWN", null, null);
        }

        private void finish(String state, BigDecimal cost, TokenUsage usage) {
            transaction.executeWithoutResult(tx -> {
                int rows = db.update("""
                        UPDATE llm_budget_calls SET state = ?, finished_at = ?, cost_usd = ?,
                            input_tokens = ?, cached_tokens = ?, write_tokens = ?, output_tokens = ?
                        WHERE id = ? AND state = 'HELD'
                        """, state, Timestamp.from(clock.instant()), cost,
                        usage == null ? null : usage.getInputTokens(), usage == null ? null : usage.getCachedTokens(),
                        usage == null ? null : usage.getCacheWriteTokens(), usage == null ? null : usage.getOutputTokens(), id);
                if (rows != 1) throw new IllegalStateException("Reservation already finalized or missing");
                if (purpose == null) return;
                // Compare at the original rate, including any write premium. Never guess a missing counter.
                BigDecimal savings = usage != null && cacheReadReported && cacheWriteReported
                        ? tariff.cost(new TokenUsage(usage.getInputTokens(), usage.getOutputTokens())).subtract(cost)
                        : null;
                if (breakdown == null) {
                    db.update("""
                            INSERT INTO context_measurements (call_id, purpose, cache_read_reported, cache_write_reported, cache_savings_usd)
                            VALUES (?, ?, ?, ?, ?)
                            """, id, purpose.name(), cacheReadReported, cacheWriteReported, savings);
                } else {
                    var b = breakdown;
                    var selection = b.selection();
                    var c = b.calibration();
                    db.update("""
                            INSERT INTO context_measurements (call_id, purpose, cache_read_reported, window_tokens,
                                reserved_output_tokens, threshold_percent, instructions, tool_definitions,
                                history, tool_results, memory, summary, framing, compaction_rounds, initial_input,
                                limited_results, original_tool_results, dynamic_tools, available_tools,
                                sent_tools, full_definition_tokens, cache_write_reported, cache_savings_usd,
                                jtokkit_input, calibration_permille, calibration_samples, margin_percent,
                                calibration_profile, offset_tokens)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """, id, purpose.name(), cacheReadReported, b.windowTokens(), b.reservedOutputTokens(),
                            b.thresholdPercent(), b.instructions(), b.toolDefinitions(), b.history(), b.toolResults(),
                            b.memory(), b.summary(), b.framing(), b.compactionRounds(), b.initialInput(),
                            b.limitedResults(), b.originalToolResults(), selection.enabled(), selection.available(),
                            String.join(",", selection.sent()), selection.fullDefinitionTokens(), cacheWriteReported, savings,
                            c == null ? null : b.rawInput(), c == null ? null : c.permille(),
                            c == null ? null : c.samples(), c == null ? null : c.marginPercent(),
                            c == null ? null : c.profile(), c == null ? null : b.estimatedInput() - b.rawInput());
                }
            });
            finished = true;
        }
    }
}
