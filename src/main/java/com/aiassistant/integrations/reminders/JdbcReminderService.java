package com.aiassistant.integrations.reminders;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.common.Page;
import com.aiassistant.contracts.common.PageRequest;
import com.aiassistant.contracts.reminder.Recurrence;
import com.aiassistant.contracts.reminder.Reminder;
import com.aiassistant.contracts.reminder.ReminderRequest;
import com.aiassistant.contracts.reminder.ReminderService;
import com.aiassistant.contracts.reminder.ReminderStatus;
import com.aiassistant.contracts.tool.ToolExecutionContext;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

@Service
class JdbcReminderService implements ReminderService {
    private static final Logger LOG = LoggerFactory.getLogger(JdbcReminderService.class);
    private static final int MAX_ATTEMPTS = 8;
    private static final int CLAIM_SECONDS = 120;
    private final JdbcTemplate db;
    private final ObjectMapper json;

    JdbcReminderService(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    @Override
    @Transactional
    public Reminder create(ReminderRequest request, ToolExecutionContext context) {
        UUID owner = context.getExecution().getOwnerId();
        UUID id = context.getToolInvocationId();
        Instant first = request.getFirstAt().truncatedTo(ChronoUnit.MICROS);
        String text = request.getText();
        ZoneId zone = request.getZoneId();
        if (text.isBlank() || text.length() > 2000 || text.indexOf(0) >= 0
                || !ZoneId.getAvailableZoneIds().contains(zone.getId())) {
            throw error(ErrorCode.INVALID_ARGUMENT, "Use a nonempty reminder text up to 2000 characters and an IANA zone");
        }
        var saved = db.query("""
            INSERT INTO reminders (id, owner_id, text, first_at, next_at, zone_id, local_time, recurrence, status)
            SELECT ?, id, ?, ?, ?, ?, ?, ?, 'ACTIVE' FROM owners
            WHERE id = ? AND ? > statement_timestamp()
            ON CONFLICT (id) DO NOTHING RETURNING *
            """, JdbcReminderService::reminder, id, text, atUtc(first), atUtc(first), zone.getId(),
            first.atZone(zone).toLocalTime(), request.getRecurrence().name(), owner, atUtc(first));
        if (!saved.isEmpty()) {
            return saved.getFirst();
        }
        var existing = db.query("""
            SELECT * FROM reminders WHERE owner_id = ? AND id = ?
            """, (rs, row) -> {
                var previous = reminder(rs, row);
                if (!text.equals(previous.getText()) || !first.equals(instant(rs, "first_at"))
                        || !zone.equals(previous.getZoneId()) || request.getRecurrence() != previous.getRecurrence()) {
                    throw error(ErrorCode.CONFLICT, "Invocation already created a different reminder");
                }
                return previous;
            }, owner, id).stream().findFirst();
        return existing.orElseThrow(() -> error(ErrorCode.INVALID_ARGUMENT, "Reminder time must be in the future"));
    }

    @Override
    public Page<Reminder> list(UUID owner, PageRequest page) {
        var rows = db.query("""
            SELECT * FROM reminders WHERE owner_id = ?
            ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?
            """, JdbcReminderService::reminder, owner, page.getLimit() + 1, page.getOffset());
        int size = Math.min(rows.size(), page.getLimit());
        return new Page<>(rows.subList(0, size), page.getOffset(), rows.size() > size);
    }

    @Override
    @Transactional
    public void cancel(UUID owner, UUID id) {
        int changed = db.update("""
            UPDATE reminders SET status = 'CANCELLED', next_at = NULL
            WHERE owner_id = ? AND id = ? AND status = 'ACTIVE'
            """, owner, id);
        if (changed > 0) {
            db.update("""
                UPDATE reminder_deliveries SET status = 'FAILED', next_attempt_at = NULL, last_error = CAST(? AS jsonb)
                WHERE reminder_id = ? AND status = 'PENDING'
                """, encode(new ErrorInfo(ErrorCode.INTERRUPTED, "Reminder was cancelled", false)), id);
            return;
        }
        var status = db.queryForList("SELECT status FROM reminders WHERE owner_id = ? AND id = ?",
            String.class, owner, id).stream().findFirst()
            .orElseThrow(() -> error(ErrorCode.NOT_FOUND, "Reminder not found"));
        if (!status.equals("CANCELLED")) {
            throw error(ErrorCode.CONFLICT, "Reminder is already completed");
        }
    }

    @Transactional
    Optional<Attempt> claim(UUID owner) {
        var due = db.query("""
            SELECT r.*, d.id AS delivery_id, d.attempts
            FROM reminders r LEFT JOIN reminder_deliveries d ON d.reminder_id = r.id AND d.scheduled_at = r.next_at
            WHERE r.owner_id = ? AND r.status = 'ACTIVE' AND r.next_at <= now()
              AND (d.id IS NULL OR (d.status IN ('PENDING','SENDING') AND d.next_attempt_at <= now()))
            ORDER BY r.next_at, r.id LIMIT 1 FOR UPDATE OF r SKIP LOCKED
            """, (rs, row) -> {
                var reminder = reminder(rs, row);
                UUID existing = rs.getObject("delivery_id", UUID.class);
                return new Attempt(reminder, instant(rs, "first_at"), rs.getObject("local_time", LocalTime.class),
                    existing == null ? deliveryId(reminder) : existing, rs.getInt("attempts") + 1);
            }, owner).stream().findFirst();
        if (due.isEmpty()) {
            return Optional.empty();
        }
        var attempt = due.get();
        if (attempt.number() > MAX_ATTEMPTS) {
            int failed = db.update("""
                UPDATE reminder_deliveries SET status = 'FAILED', next_attempt_at = NULL,
                    last_error = CAST(? AS jsonb)
                WHERE id = ? AND status = 'SENDING' AND attempts >= ? AND next_attempt_at <= now()
                """, encode(new ErrorInfo(ErrorCode.INTERRUPTED, "Last delivery attempt expired; outcome unknown", false)),
                attempt.deliveryId(), MAX_ATTEMPTS);
            if (failed > 0) {
                LOG.warn("Reminder delivery {} has an unknown outcome after its final attempt", attempt.deliveryId());
            }
            return Optional.empty();
        }
        return db.query("""
            INSERT INTO reminder_deliveries (id, reminder_id, scheduled_at, status, attempts, next_attempt_at)
            VALUES (?, ?, ?, 'SENDING', 1, now() + (? * INTERVAL '1 second'))
            ON CONFLICT (reminder_id, scheduled_at) DO UPDATE SET status = 'SENDING',
                attempts = reminder_deliveries.attempts + 1, next_attempt_at = EXCLUDED.next_attempt_at
            WHERE reminder_deliveries.status IN ('PENDING','SENDING')
              AND reminder_deliveries.next_attempt_at <= now() AND reminder_deliveries.attempts < ?
            RETURNING id, attempts
            """, (rs, row) -> new Attempt(attempt.reminder(), attempt.firstAt(), attempt.localTime(),
                rs.getObject("id", UUID.class), rs.getInt("attempts")),
            attempt.deliveryId(), attempt.reminder().getId(), atUtc(attempt.reminder().getNextAt()),
            CLAIM_SECONDS, MAX_ATTEMPTS).stream().findFirst();
    }

    @Transactional
    void sent(Attempt attempt) {
        UUID id = attempt.reminder().getId();
        if (lockStatus(id) == null) {
            return;
        }
        int finished = db.update("""
            UPDATE reminder_deliveries SET status = 'SENT', sent_at = statement_timestamp(),
                next_attempt_at = NULL, last_error = NULL WHERE id = ? AND attempts = ? AND status = 'SENDING'
            """, attempt.deliveryId(), attempt.number());
        if (finished > 0) {
            Instant delivered = db.queryForObject("SELECT sent_at FROM reminder_deliveries WHERE id = ?",
                OffsetDateTime.class, attempt.deliveryId()).toInstant();
            Instant scheduled = attempt.reminder().getNextAt();
            Instant next = ReminderSchedule.next(attempt.reminder().getRecurrence(), attempt.firstAt(),
                attempt.reminder().getZoneId(), attempt.localTime(), delivered.isAfter(scheduled) ? delivered : scheduled);
            db.update("UPDATE reminders SET next_at = ?, status = ? WHERE id = ? AND status = 'ACTIVE'",
                next == null ? null : atUtc(next), next == null ? "COMPLETED" : "ACTIVE", id);
        }
    }

    @Transactional
    boolean failed(Attempt attempt, ErrorInfo error) {
        String status = lockStatus(attempt.reminder().getId());
        boolean retry = "ACTIVE".equals(status) && error.isRetryable() && attempt.number() < MAX_ATTEMPTS;
        long delay = Math.max(error.getCode() == ErrorCode.RATE_LIMITED ? 60 : 5, 5L << (attempt.number() - 1));
        int finished = db.update("""
            UPDATE reminder_deliveries SET status = ?, last_error = CAST(? AS jsonb),
                next_attempt_at = CASE WHEN ? THEN now() + (? * INTERVAL '1 second') ELSE NULL END
            WHERE id = ? AND attempts = ? AND status = 'SENDING'
            """, retry ? "PENDING" : "FAILED", encode(error), retry, delay, attempt.deliveryId(), attempt.number());
        return finished > 0 && !retry && "ACTIVE".equals(status);
    }

    private String lockStatus(UUID id) {
        return db.queryForList("SELECT status FROM reminders WHERE id = ? FOR UPDATE", String.class, id)
            .stream().findFirst().orElse(null);
    }

    private String encode(ErrorInfo error) {
        try {
            return json.writeValueAsString(error);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to serialize reminder delivery error", e);
        }
    }

    private static Reminder reminder(ResultSet rs, int row) throws SQLException {
        return new Reminder(rs.getObject("id", UUID.class), rs.getObject("owner_id", UUID.class), rs.getString("text"),
            instant(rs, "next_at"), ZoneId.of(rs.getString("zone_id")),
            Recurrence.valueOf(rs.getString("recurrence")), ReminderStatus.valueOf(rs.getString("status")));
    }

    private static UUID deliveryId(Reminder reminder) {
        return UUID.nameUUIDFromBytes((reminder.getId() + "/" + reminder.getNextAt()).getBytes(StandardCharsets.UTF_8));
    }

    private static OffsetDateTime atUtc(Instant at) {
        return at.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static ContractException error(ErrorCode code, String message) {
        return new ContractException(new ErrorInfo(code, message, false));
    }

    record Attempt(Reminder reminder, Instant firstAt, LocalTime localTime, UUID deliveryId, int number) {}
}
