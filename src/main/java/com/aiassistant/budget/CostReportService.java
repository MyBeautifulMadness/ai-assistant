package com.aiassistant.budget;

import com.aiassistant.budget.CostReport.Model;
import com.aiassistant.budget.CostReport.Usage;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class CostReportService {
    private final JdbcTemplate db;
    private final BudgetController budget;
    private final CbrRateService rates;

    public CostReportService(JdbcTemplate db, BudgetController budget, CbrRateService rates) {
        this.db = db;
        this.budget = budget;
        this.rates = rates;
    }

    // Keep the reserves and breakdown on the same snapshot even if a call settles mid-report.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CostReport report(String date) {
        BudgetStatus status = budget.ledgerStatus();
        LocalDate day = reportDay(date, status.day());
        var rate = rates.forDay(day);
        Usage zero = Usage.empty(rate);
        // The ledger survives dialog deletion. Do not join tasks or reprice old usage.
        // Before explicit reporting flags, only a positive cache read was unambiguous.
        var rows = db.query("""
                WITH calls AS (
                    SELECT b.model, b.workload, b.input_tokens, b.output_tokens, b.cached_tokens, b.cost_usd,
                           CASE WHEN b.operation = 'EMBED' THEN 'EMBED'
                                ELSE coalesce(m.purpose, regexp_replace(b.routing_reason,
                                     '_(BELOW_10_PERCENT|ASTRA_RESERVE_UNAVAILABLE)$', ''), 'UNCLASSIFIED')
                           END AS purpose,
                           b.operation = 'CHAT' AND b.cached_tokens IS NOT NULL AND b.input_tokens IS NOT NULL
                               AND coalesce(m.cache_read_reported, b.cached_tokens > 0) AS measured
                    FROM llm_budget_calls b LEFT JOIN context_measurements m ON m.call_id = b.id
                    WHERE b.budget_day = ? AND b.state = 'SETTLED'
                )
                SELECT model, workload, purpose, count(*) AS calls, sum(input_tokens) AS input_tokens,
                       sum(output_tokens) AS output_tokens, sum(cost_usd) AS cost_usd,
                       count(*) FILTER (WHERE measured) AS cache_calls,
                       count(*) FILTER (WHERE measured AND cached_tokens > 0) AS hits,
                       sum(input_tokens) FILTER (WHERE measured) AS cache_input,
                       sum(cached_tokens) FILTER (WHERE measured) AS cached
                FROM calls GROUP BY model, workload, purpose ORDER BY model, purpose, workload
                """, (rs, i) -> {
            BigDecimal usd = rs.getBigDecimal("cost_usd");
            return new Row(rs.getString("model"), rs.getString("workload"), rs.getString("purpose"),
                    new Usage(rs.getLong("calls"), rs.getLong("input_tokens"), rs.getLong("output_tokens"),
                            usd, rate == null ? null : usd.multiply(rate.rubPerUsd()), rs.getLong("cache_calls"), rs.getLong("hits"),
                            rs.getLong("cache_input"), rs.getLong("cached")));
        }, day);

        var models = new LinkedHashMap<String, Model>();
        rows.stream().collect(Collectors.groupingBy(Row::model, LinkedHashMap::new, Collectors.toList()))
                .forEach((route, group) -> models.put(route, new Model(ModelTariff.displayName(route),
                        total(group, zero), workloads(group, zero), groupBy(group, Row::purpose))));
        // Today's live reservations must never appear in a historical report.
        boolean today = day.equals(status.day());
        var usage = today ? status.backgroundPlan().usage()
                : BudgetHistory.days(db, day, day, java.time.ZoneId.of(status.zone())).stream()
                .findFirst().map(BudgetHistory.Day::usage).orElse(null);
        return new CostReport(day, status.zone(), rate, today ? new CostReport.Budget(status) : null, usage,
                total(rows, zero), workloads(rows, zero), groupBy(rows, Row::purpose), models);
    }

    private static LocalDate reportDay(String value, LocalDate today) {
        if (value == null || value.isBlank()) return today;
        try {
            LocalDate day = LocalDate.parse(value.strip());
            if (day.getYear() > 0 && !day.isAfter(today)) return day;
        } catch (DateTimeParseException ignored) {
            // Both interfaces use the same error for invalid and future dates.
        }
        throw new ContractException(new ErrorInfo(ErrorCode.INVALID_ARGUMENT,
                "Укажите прошедшую или сегодняшнюю дату в формате /cost ГГГГ-ММ-ДД.", false));
    }

    private record Row(String model, String workload, String purpose, Usage usage) {}

    private static Usage total(List<Row> rows, Usage zero) {
        return rows.stream().map(Row::usage).reduce(zero, Usage::plus);
    }

    private static Map<String, Usage> workloads(List<Row> rows, Usage zero) {
        var result = groupBy(rows, Row::workload);
        result.putIfAbsent("OWNER", zero);
        result.putIfAbsent("BACKGROUND", zero);
        return result;
    }

    private static Map<String, Usage> groupBy(List<Row> rows, Function<Row, String> key) {
        return rows.stream().collect(Collectors.toMap(key, Row::usage, Usage::plus, LinkedHashMap::new));
    }
}
