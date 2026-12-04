package com.aiassistant.integrations.reminders;

import com.aiassistant.contracts.reminder.Recurrence;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

class ReminderScheduleTest {
    private static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");
    private static final LocalTime HALF_PAST_TWO = LocalTime.of(2, 30);

    @Test
    void dailyScheduleShiftsThroughGapAndThenRestoresOriginalLocalTime() {
        var first = Instant.parse("2026-03-28T01:30:00Z");
        var gap = ReminderSchedule.next(Recurrence.DAILY, first, BERLIN, HALF_PAST_TWO, first);
        assertThat(gap).isEqualTo(Instant.parse("2026-03-29T01:30:00Z"));
        assertThat(gap.atZone(BERLIN).toLocalTime()).isEqualTo(LocalTime.of(3, 30));
        assertThat(ReminderSchedule.next(Recurrence.DAILY, first, BERLIN, HALF_PAST_TWO, gap))
            .isEqualTo(Instant.parse("2026-03-30T00:30:00Z"));
    }

    @Test
    void weeklyScheduleUsesEarlierOffsetAndSkipsMissedWeeks() {
        var first = Instant.parse("2026-10-18T00:30:00Z");
        assertThat(ReminderSchedule.next(Recurrence.WEEKLY, first, BERLIN, HALF_PAST_TWO, first))
            .isEqualTo(Instant.parse("2026-10-25T00:30:00Z"));
        assertThat(ReminderSchedule.next(Recurrence.WEEKLY, first, BERLIN, HALF_PAST_TWO,
            Instant.parse("2026-11-09T12:00:00Z"))).isEqualTo(Instant.parse("2026-11-15T01:30:00Z"));
    }

    @Test
    void singleReminderHasNoNextOccurrence() {
        var first = Instant.parse("2026-12-03T01:30:00Z");
        assertThat(ReminderSchedule.next(Recurrence.ONCE, first, BERLIN, HALF_PAST_TWO, first)).isNull();
    }
}
