package com.aiassistant.budget;

import com.aiassistant.budget.subscription.SubscriptionLimits;
import com.aiassistant.budget.subscription.SubscriptionMonitor;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.TokenUsage;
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
        SubscriptionLimits limits = monitor.current();
        Instant now = clock.instant();
        return status(LocalDate.ofInstant(now, clock.getZone()), now, limits);
    }

    private BudgetStatus status(LocalDate day, Instant now, SubscriptionLimits limits) {
        var owner = activity.status(now);
        Timestamp since = owner.extraSince() == null ? null : Timestamp.from(owner.extraSince());
        var pace = limits == null ? null : pacer.assess(limits, now);
        return db.queryForObject("""
                SELECT coalesce((SELECT limit_usd FROM llm_budget_days WHERE budget_day = ?), ?) AS daily_limit,
                       coalesce(sum(cost_usd), 0) AS spent,
                       coalesce(sum(maximum_usd) FILTER (WHERE state = 'HELD'), 0) AS held,
                       coalesce(sum(maximum_usd) FILTER (WHERE state = 'UNKNOWN'), 0) AS unknown,
                       coalesce(sum(coalesce(cost_usd, maximum_usd))
                           FILTER (WHERE workload = 'BACKGROUND'), 0) AS background,
                       coalesce(sum(coalesce(cost_usd, maximum_usd))
                           FILTER (WHERE started_at < ?), 0) AS committed_before,
                       coalesce(sum(coalesce(cost_usd, maximum_usd))
                           FILTER (WHERE workload = 'OWNER' AND started_at < ?), 0) AS owner_before,
                       bool_or(workload = 'OWNER' AND state = 'HELD' AND task_deadline > ?) AS owner_held,
                       coalesce(sum(maximum_usd) FILTER (WHERE workload = 'BACKGROUND' AND state = 'HELD'
                                AND task_deadline > ?), 0) AS pending_background,
                       bool_or(cost_usd > maximum_usd) AS blocked
                FROM llm_budget_calls WHERE budget_day = ?
                """, (rs, row) -> BudgetStatus.calculate(day, clock.getZone(), rs.getBigDecimal("daily_limit"),
                rs.getBigDecimal("spent"), rs.getBigDecimal("held"), rs.getBigDecimal("unknown"),
                rs.getBigDecimal("background"), rs.getBoolean("blocked"),
                new OwnerActivity.Status(owner.busy() || rs.getBoolean("owner_held"), owner.extraSince(), owner.extraUntil()),
                rs.getBigDecimal("committed_before"), rs.getBigDecimal("owner_before"),
                rs.getBigDecimal("pending_background"), now, pace, pacer.schedule()),
                day, configuredLimit, since, since, Timestamp.from(now), Timestamp.from(now), day);
    }

    public Hold reserve(ExecutionContext context, String model, boolean chat, int outputLimit, int inputs) {
        if (chat ? outputLimit < 1 : inputs < 1) throw new IllegalArgumentException("Invalid request size");
        ModelTariff tariff = ModelTariff.resolve(model, chat);
        BigDecimal maximum = tariff.maximum(outputLimit, inputs);
        boolean background = context.workload() == BACKGROUND;
        // Never run the Codex RPC inside the ledger lock or on the owner's generation path.
        SubscriptionLimits limits = background && tariff == ModelTariff.ASTRA ? monitor.current() : null;
        while (true) {
            Hold hold = attempt(context, model, chat, tariff, maximum, limits);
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

    private Hold attempt(ExecutionContext context, String model, boolean chat, ModelTariff tariff,
            BigDecimal maximum, SubscriptionLimits limits) {
        boolean background = context.workload() == BACKGROUND;
        return transaction.execute(tx -> {
            LocalDate day = LocalDate.now(clock);
            db.update("INSERT INTO llm_budget_days VALUES (?, ?) ON CONFLICT DO NOTHING", day, configuredLimit);
            // Read the totals in a separate statement AFTER taking the lock to see concurrent commits.
            db.queryForObject("SELECT budget_day FROM llm_budget_days WHERE budget_day = ? FOR UPDATE",
                    LocalDate.class, day);
            BudgetStatus budget = status(day, clock.instant(), limits);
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
            BigDecimal available = background ? budget.backgroundAvailableUsd() : budget.availableUsd();
            if (budget.blocked()) throw tariffExceeded();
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
            if (limits != null && !budget.subscription().ready()) {
                throw new ContractException(new ErrorInfo(ErrorCode.RATE_LIMITED,
                        "Фон Astra · " + budget.subscription().explanation(clock.getZone()), true));
            }
            UUID id = UUID.randomUUID();
            db.update("""
                    INSERT INTO llm_budget_calls
                        (id, budget_day, task_id, workload, model, operation, started_at, state, maximum_usd, task_deadline)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 'HELD', ?, ?)
                    """, id, day, context.getTaskId(), context.workload().name(), model, chat ? "CHAT" : "EMBED",
                    Timestamp.from(now), maximum, Timestamp.from(context.getDeadline()));
            return new Hold(id, tariff, maximum);
        });
    }

    private static ContractException tariffExceeded() {
        return new ContractException(new ErrorInfo(ErrorCode.BUDGET_EXCEEDED,
                "Расход превысил максимум тарифа. Вызовы остановлены до обновления бюджета.", false));
    }

    public final class Hold implements AutoCloseable {
        private final UUID id;
        private final ModelTariff tariff;
        private final BigDecimal maximum;
        private boolean finished;

        private Hold(UUID id, ModelTariff tariff, BigDecimal maximum) {
            this.id = id;
            this.tariff = tariff;
            this.maximum = maximum;
        }

        public BigDecimal maximum() {
            return maximum;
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
            });
            finished = true;
        }
    }
}
