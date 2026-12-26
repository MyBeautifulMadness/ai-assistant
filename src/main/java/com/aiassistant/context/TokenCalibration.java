package com.aiassistant.context;

import com.aiassistant.contracts.memory.ContextBreakdown.Calibration;
import com.aiassistant.contracts.tool.ToolDefinition;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

/** Rebuild a rolling correction from finalized calls, without caching prompts or updating mutable counters. */
@Component
public final class TokenCalibration {
    private final JdbcTemplate db;

    public TokenCalibration(JdbcTemplate db) {
        this.db = db;
    }

    // Hash only tool definitions. Different enum values, argument types and descriptions change their cost.
    static String profile(ObjectMapper json, List<ToolDefinition> tools, boolean results, boolean stablePrefix) {
        String scope = "v2/" + (stablePrefix ? "stable/" : "inline/") + (results ? "results/" : "chat/");
        if (tools.isEmpty()) return scope + "none";
        try {
            var sorted = tools.stream().sorted(Comparator.comparing(ToolDefinition::getName)).toList();
            var bytes = json.writer().with(JsonNodeFeature.WRITE_PROPERTIES_SORTED).writeValueAsBytes(sorted);
            return scope + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Cannot identify tool schemas", e);
        }
    }

    record Sample(int raw, long actual) {}

    public Calibration forModel(String route, String profile) {
        if (route.isBlank()) return fit(profile, List.of());
        // Full input includes cache reads. Never learn from forecasts, safety margins or legacy rows.
        return fit(profile, db.query("""
                SELECT m.jtokkit_input, b.input_tokens
                FROM llm_budget_calls b JOIN context_measurements m ON m.call_id = b.id
                WHERE b.model = ? AND b.operation = 'CHAT' AND b.state = 'SETTLED' AND b.input_tokens > 0
                  AND m.calibration_profile = ? AND m.purpose <> 'COMPACTION' AND m.jtokkit_input >= 128
                  AND b.input_tokens BETWEEN (m.jtokkit_input + 1::bigint) / 2 AND 2::bigint * m.jtokkit_input
                ORDER BY b.finished_at DESC, b.id DESC LIMIT 24
                """, (rs, row) -> new Sample(rs.getInt(1), rs.getLong(2)), route, profile));
    }

    static Calibration fit(String profile, List<Sample> samples) {
        int n = samples.size();
        if (n == 0) return new Calibration(1000, 0, 8, 0, profile);
        var residuals = samples.stream().mapToLong(s -> s.actual() - s.raw()).sorted().toArray();
        double median = (residuals[(n - 1) / 2] + residuals[n / 2]) / 2.0;
        int offset = (int) Math.round(Math.clamp(median, -256, 256) * Math.min(n, 8) / 8.0);
        var fit = new Calibration(1000, n, 8, offset, profile);
        // Only shortfalls need extra room. Reserve two points above the 90th percentile,
        // with a larger floor while a schema set is still new.
        var misses = samples.stream().mapToLong(s -> {
            long forecast = fit.forecast(s.raw());
            return Math.ceilDiv(100 * (s.actual() - forecast), forecast);
        }).sorted().toArray();
        int p90 = (int) misses[Math.ceilDiv(9 * n, 10) - 1];
        int margin = Math.clamp(p90 + 2, Math.max(4, 8 - n / 2), 25);
        return new Calibration(1000, n, margin, offset, profile);
    }
}
