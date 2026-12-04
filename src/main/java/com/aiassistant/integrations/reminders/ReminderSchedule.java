package com.aiassistant.integrations.reminders;

import com.aiassistant.contracts.reminder.Recurrence;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

final class ReminderSchedule {
    private ReminderSchedule() {}

    static Instant next(Recurrence recurrence, Instant first, ZoneId zone, LocalTime time, Instant after) {
        if (recurrence == Recurrence.ONCE) {
            return null;
        }
        LocalDate anchor = first.atZone(zone).toLocalDate();
        int period = recurrence == Recurrence.DAILY ? 1 : 7;
        long days = ChronoUnit.DAYS.between(anchor, after.atZone(zone).toLocalDate());
        LocalDate date = anchor.plusDays(Math.max(0, Math.floorDiv(days, period)) * period);
        Instant candidate = date.atTime(time).atZone(zone).toInstant();
        while (!candidate.isAfter(after)) {
            date = date.plusDays(period);
            candidate = date.atTime(time).atZone(zone).toInstant();
        }
        return candidate;
    }
}
