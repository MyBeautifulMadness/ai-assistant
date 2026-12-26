package com.aiassistant.context;

import com.aiassistant.contracts.memory.ContextBreakdown;
import com.aiassistant.contracts.memory.ConversationService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

@Service
public class ContextReportService {
    private final JdbcTemplate db;
    private final ConversationService conversations;
    private final String zone;

    public ContextReportService(JdbcTemplate db, ConversationService conversations,
            @Value("${assistant.budget.zone}") String zone) {
        this.db = db;
        this.conversations = conversations;
        this.zone = zone;
    }

    public ContextReport report(UUID owner, long number) {
        var dialog = conversations.byNumber(owner, number);
        // The last normal prompt is a snapshot. All chat steps, including compaction, count towards spend.
        // Legacy zeroes cannot distinguish an unreported cache counter from an explicit miss.
        return db.queryForObject("""
                WITH calls AS (
                    SELECT b.id, b.started_at, b.model, b.input_tokens, b.output_tokens, b.cached_tokens,
                           coalesce(m.purpose, b.routing_reason, '') LIKE 'COMPACTION%' AS compacting,
                           coalesce(m.cache_read_reported, b.cached_tokens > 0) AS has_cache,
                           b.write_tokens, coalesce(m.cache_write_reported, b.write_tokens > 0) AS has_writes,
                           m.cache_savings_usd AS saving
                    FROM tasks t JOIN llm_budget_calls b ON b.task_id = t.id
                    LEFT JOIN context_measurements m ON m.call_id = b.id
                    WHERE t.owner_id = ? AND t.conversation_id = ? AND b.operation = 'CHAT'
                      AND (b.state = 'SETTLED' OR (b.state = 'UNKNOWN' AND m.call_id IS NOT NULL))
                ), totals AS (
                    SELECT count(*) AS calls, count(input_tokens) AS measured, sum(input_tokens) AS total_input,
                        sum(output_tokens) AS total_output, count(*) FILTER (WHERE compacting) AS compactions,
                        count(*) FILTER (WHERE has_cache) AS cache_calls,
                        sum(input_tokens) FILTER (WHERE has_cache) AS cache_input,
                        sum(cached_tokens) FILTER (WHERE has_cache) AS cached,
                        count(*) FILTER (WHERE has_cache AND cached_tokens > 0) AS hits,
                        count(*) FILTER (WHERE has_writes) AS write_calls,
                        sum(write_tokens) FILTER (WHERE has_writes) AS writes,
                        count(saving) AS cost_calls, sum(saving) AS savings
                    FROM calls
                )
                SELECT totals.*, latest.*, m.* FROM totals
                LEFT JOIN (SELECT * FROM calls WHERE NOT compacting ORDER BY started_at DESC, id DESC LIMIT 1) latest ON true
                LEFT JOIN context_measurements m ON m.call_id = latest.id
                """, (rs, row) -> new ContextReport(number, zone, lastCall(rs),
                        new ContextReport.Totals(rs.getLong("calls"), rs.getLong("measured"), rs.getLong("total_input"),
                                rs.getLong("total_output"), rs.getLong("compactions"), rs.getLong("cache_calls"),
                                rs.getLong("cache_input"), rs.getLong("cached"), rs.getLong("hits"),
                                rs.getLong("write_calls"), rs.getLong("writes"), rs.getLong("cost_calls"),
                                rs.getBigDecimal("savings"))), owner, dialog.getId());
    }

    private static ContextReport.LastCall lastCall(ResultSet rs) throws SQLException {
        if (rs.getTimestamp("started_at") == null) return null;
        String sent = rs.getString("sent_tools");
        var selection = sent == null ? null : new ContextBreakdown.Selection(rs.getBoolean("dynamic_tools"),
                rs.getInt("available_tools"), sent.isEmpty() ? List.of() : List.of(sent.split(",")),
                rs.getInt("full_definition_tokens"));
        var estimate = rs.getObject("window_tokens") == null ? null : new ContextBreakdown(
                rs.getInt("window_tokens"), rs.getInt("reserved_output_tokens"), rs.getInt("threshold_percent"),
                rs.getInt("instructions"), rs.getInt("tool_definitions"), rs.getInt("history"), rs.getInt("tool_results"),
                rs.getInt("memory"), rs.getInt("summary"), rs.getInt("framing"), rs.getInt("compaction_rounds"),
                rs.getLong("initial_input"), rs.getInt("limited_results"),
                rs.getObject("original_tool_results") == null ? rs.getLong("tool_results") : rs.getLong("original_tool_results"),
                selection, rs.getObject("jtokkit_input") == null ? null : new ContextBreakdown.Calibration(
                        rs.getInt("calibration_permille"), rs.getInt("calibration_samples"), rs.getInt("margin_percent"),
                        rs.getInt("offset_tokens"), rs.getString("calibration_profile")));
        String model = switch (rs.getString("model")) {
            case "chatgpt_plan/gpt-6.3-astra" -> "GPT-6.3 Astra";
            case "chatgpt_plan/gpt-6.2-sol" -> "GPT-6.2 Sol";
            case "openai/qwen3:4b-instruct-2507-q4_K_M" -> "Qwen3 4B Instruct";
            case "openai/gpt-4o-mini" -> "GPT-4o mini";
            default -> "модель неизвестна";
        };
        return new ContextReport.LastCall(rs.getTimestamp("started_at").toInstant(), model,
                rs.getObject("input_tokens", Long.class), rs.getObject("output_tokens", Long.class),
                rs.getBoolean("has_cache") ? rs.getObject("cached_tokens", Long.class) : null,
                rs.getBoolean("has_writes") ? rs.getObject("write_tokens", Long.class) : null, estimate);
    }
}
