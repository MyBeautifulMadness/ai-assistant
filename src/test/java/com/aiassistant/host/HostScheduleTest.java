package com.aiassistant.host;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.*;

class HostScheduleTest {
    private static final Instant DAY = Instant.parse("2026-12-23T17:00:00Z");
    private final HostSchedule host = new HostSchedule("Asia/Tomsk", "10:00", "00:00", Duration.ofMinutes(30));

    @Test
    void distributesOnlyOverTheUsablePartOfTheDay() {
        var midnight = DAY.plusSeconds(86400);
        assertThat(host.workingMillis(DAY, midnight)).isEqualTo(Duration.ofMinutes(810).toMillis());
        assertThat(host.afterWork(DAY, midnight, 0)).isEqualTo(DAY.plusSeconds(36000));
        assertThat(host.afterWork(DAY, midnight, Duration.ofMinutes(405).toMillis()))
                .isEqualTo(DAY.plusSeconds(16 * 3600 + 45 * 60));
        assertThat(host.workingMillis(DAY, DAY.plusSeconds(7 * 86400))).isEqualTo(Duration.ofMinutes(5670).toMillis());
    }

    @Test
    void skipsSleepForCooldownAndChecksWhetherLongTasksFit() {
        Instant evening = DAY.plusSeconds(23 * 3600);
        assertThat(host.fits(evening, Duration.ofMinutes(50))).isTrue();
        assertThat(host.fits(evening, Duration.ofMinutes(61))).isFalse();
        assertThat(host.fits(evening.plusSeconds(1800), Duration.ofSeconds(1))).isFalse();
        Instant tomorrow = DAY.plusSeconds(34 * 3600);
        assertThat(host.nextStart(evening.plusSeconds(1800))).isEqualTo(tomorrow);
        assertThat(host.afterWork(evening, tomorrow.plusSeconds(3600), 3600000)).isEqualTo(tomorrow.plusSeconds(1800));
        assertThat(host.fits(DAY.plusSeconds(36000), Duration.ofMinutes(5))).isTrue();
    }

    @Test
    void supportsOvernightShiftsAndRejectsAnEmptyInterval() {
        var night = new HostSchedule("Asia/Tomsk", "21:00", "06:00", Duration.ofMinutes(30));
        assertThat(night.fits(DAY, Duration.ofHours(5))).isTrue();
        assertThat(night.nextStart(DAY.plusSeconds(6 * 3600))).isEqualTo(DAY.plusSeconds(21 * 3600));
        assertThat(night.workingMillis(DAY, DAY.plusSeconds(86400))).isEqualTo(Duration.ofMinutes(510).toMillis());
        assertThatThrownBy(() -> new HostSchedule("UTC", "09:00", "10:00", Duration.ofHours(1)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
