package com.aiassistant.budget;

import com.aiassistant.budget.SubscriptionPacer.Change;
import com.aiassistant.budget.SubscriptionPacer.History;
import com.aiassistant.budget.subscription.SubscriptionLimits;
import com.aiassistant.budget.subscription.SubscriptionLimits.Sample;
import com.aiassistant.budget.subscription.SubscriptionLimits.Window;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.time.Instant;

import static com.aiassistant.budget.SubscriptionPace.State.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SubscriptionPacerTest {
    private static final Instant NOW = Instant.parse("2026-12-24T10:00:00Z");
    private static final Instant SHORT = NOW.plus(Duration.ofHours(5));
    private static final Instant WEEK = NOW.plus(Duration.ofHours(66));
    private static final History IDLE = new History(false, null, null, null, null);
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final SubscriptionPacer pacer = new SubscriptionPacer(db, 15, Duration.ofMinutes(1));

    private Sample sample(int shortLeft, int weekLeft) {
        return new Sample(NOW, "plus", new Window(100 - shortLeft, SHORT), new Window(100 - weekLeft, WEEK), false);
    }

    @Test
    void weeklyQuotaSlowsFullFiveHourWindowAndSpeedsUpAsResetApproaches() {
        var ample = pacer.decide(sample(100, 100), NOW, IDLE);
        assertThat(ample.intervalSeconds()).isEqualTo(60);
        var scarce = pacer.decide(sample(100, 19), NOW, IDLE);
        assertThat(scarce.ready()).isTrue();
        assertThat(scarce.weeklyFree()).isEqualTo(4);
        assertThat(scarce.limitingWindow()).isEqualTo("неделя");
        assertThat(scarce.intervalSeconds()).isEqualTo(501);
        var later = new Sample(NOW, "plus", new Window(0, SHORT.minusSeconds(10800)),
                new Window(81, NOW.plusSeconds(3600)), false);
        assertThat(pacer.decide(later, NOW, IDLE).intervalSeconds()).isEqualTo(30);
        assertThat(pacer.decide(sample(16, 95), NOW, IDLE).intervalSeconds()).isEqualTo(5100);
    }

    @Test
    void pausesIfEitherReserveIsReachedAndAcceptsOnlyAConfirmedReset() {
        assertThat(pacer.decide(sample(15, 99), NOW, IDLE).state()).isEqualTo(RESERVE);
        assertThat(pacer.decide(sample(90, 14), NOW, IDLE).retryAt()).isEqualTo(WEEK);
        assertThat(pacer.decide(sample(0, 0), NOW, IDLE).retryAt()).isEqualTo(WEEK);
        var custom = new SubscriptionPacer(db, 25, Duration.ofMinutes(1));
        assertThat(custom.decide(sample(99, 24), NOW, IDLE).state()).isEqualTo(RESERVE);
        assertThatThrownBy(() -> new SubscriptionPacer(db, 14, Duration.ofMinutes(1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void throttlesObservedSharedConsumptionWithoutMovingTheDeadlineOrCarryingItAcrossReset() {
        var before = new Window(81, WEEK);
        var after = new Window(82, WEEK.plusSeconds(1));
        History charged = new History(false, NOW.plusSeconds(8), NOW, null, new Change(before, after));
        var later = NOW.plusSeconds(60);
        var sample = new Sample(later, "plus", new Window(1, SHORT), after, false);
        var wait = pacer.decide(sample, later, charged);
        assertThat(wait.state()).isEqualTo(WAIT);
        // One of four spendable percentage points disappeared. Wait a quarter of 66 hours (+ jitter).
        assertThat(wait.retryAt()).isEqualTo(NOW.plusSeconds(59401));
        assertThat(pacer.decide(sample, later.plusSeconds(80), charged).retryAt()).isEqualTo(wait.retryAt());
        var reset = new Sample(later, "plus", new Window(0, SHORT), new Window(0, NOW.plusSeconds(604800)), false);
        assertThat(pacer.decide(reset, later, charged).ready()).isTrue();
    }

    @Test
    void spreadsRoundedTicksOverBothChargedAndUnchangedReadings() {
        var trend = new SubscriptionPace.Trend(8, 2);
        var before = new Window(0, WEEK);
        for (int tick : new int[]{0, 1}) {
            var change = new Change(before, new Window(tick, WEEK), trend);
            var history = new History(false, NOW.plusSeconds(5), NOW, null, change);
            var at = NOW.plusSeconds(20);
            var sample = new Sample(at, "plus", new Window(0, SHORT), change.after(), false);
            var pace = pacer.decide(sample, at, history);
            assertThat(pace.state()).isEqualTo(WAIT);
            assertThat(pace.weeklyTrend()).isEqualTo(trend);
            assertThat(pace.intervalSeconds()).isEqualTo(Math.ceilDiv(66L * 3600 * 2, 8 * 85));
            assertThat(pace.describe()).contains("2 п.п.", "вызовов 8");
            assertThat(pacer.decide(sample, at.plusSeconds(10), history).retryAt()).isEqualTo(pace.retryAt());
        }
    }

    @Test
    void retainsFullPressureOnSharpChangesLowBalanceAndInsufficientHistory() {
        for (var move : new Change[]{
                new Change(new Window(0, WEEK),new Window(2, WEEK),new SubscriptionPace.Trend(12,1)),
                new Change(new Window(79, WEEK),new Window(80, WEEK),new SubscriptionPace.Trend(12,1)),
                new Change(new Window(0, WEEK),new Window(1, WEEK),new SubscriptionPace.Trend(5,1))}) {
            var history = new History(false, NOW.plusSeconds(5), NOW, null, move);
            var at = NOW.plusSeconds(30);
            var sample = new Sample(at, "plus", new Window(0, SHORT), move.after(), false);
            var pace = pacer.decide(sample, at, history);
            assertThat(pace.weeklyTrend()).isNull();
            assertThat(pace.intervalSeconds()).isEqualTo(Math.ceilDiv(66L * 3600 * move.drop(),
                    move.before().getRemainingPercent() - 15));
        }
    }

    @Test
    void lowerBalanceCannotShortenAnExistingPauseOnAnUnchangedMeter() {
        var flat = new Window(79, WEEK);
        var move = new Change(flat, flat, new SubscriptionPace.Trend(12, 1));
        var history = new History(false, NOW.plusSeconds(5), NOW, null, move);
        var at = NOW.plusSeconds(30);
        var normal = new Sample(at, "plus", new Window(0, SHORT), flat, false);
        var scarce = new Sample(at, "plus", normal.fiveHour(), new Window(80, WEEK), false);
        assertThat(pacer.decide(scarce, at, history).intervalSeconds())
                .isGreaterThanOrEqualTo(pacer.decide(normal, at, history).intervalSeconds());
    }

    @Test
    void fiveHourBurstCanStillOutweighSmoothedWeekAndResetCancelsOldTrend() {
        var fast = new Change(new Window(16, SHORT), new Window(21, SHORT));
        var slow = new Change(new Window(2, WEEK), new Window(3, WEEK), new SubscriptionPace.Trend(16, 2));
        var history = new History(false, NOW.plusSeconds(10), NOW, fast, slow);
        var at = NOW.plusSeconds(30);
        var sample = new Sample(at, "plus", fast.after(), slow.after(), false);
        var pace = pacer.decide(sample, at, history);
        assertThat(pace.limitingWindow()).isEqualTo("5 часов");
        assertThat(pace.fiveHourTrend()).isNull();
        assertThat(pace.weeklyTrend()).isEqualTo(slow.trend());
        assertThat(pace.describe()).contains("Сглаживание · неделя").doesNotContain("Сглаживание · 5 ч");
        assertThat(pace.intervalSeconds()).isEqualTo(Math.ceilDiv(18000 * 5, 69));
        var reset = new Sample(at, "plus", new Window(0, SHORT.plusSeconds(300)),
                new Window(0, WEEK.plusSeconds(240)), false);
        assertThat(pacer.decide(reset, at, history).weeklyTrend()).isNull();
        assertThat(pacer.decide(reset, at, history).intervalSeconds()).isLessThan(90);
    }

    @Test
    void missingStaleOrPartialDataNeverAuthorizesWork() {
        for (var state : SubscriptionLimits.State.values()) {
            if (state == SubscriptionLimits.State.CURRENT) continue;
            var limits = new SubscriptionLimits(state, "UTC", sample(99,99), null);
            assertThat(pacer.assess(limits, NOW).ready()).isFalse();
        }
        for (Sample bad : new Sample[]{
                new Sample(NOW, "plus", null, new Window(0, WEEK), true),
                new Sample(NOW, "plus", new Window(0, SHORT), null, false),
                new Sample(NOW, "plus", new Window(0, SHORT), new Window(0, null), true),
                new Sample(NOW, "plus", new Window(0, NOW), new Window(0, WEEK), true),
                new Sample(NOW.minusSeconds(31), "plus", new Window(0, SHORT), new Window(0, WEEK), true)}) {
            var limits = new SubscriptionLimits(SubscriptionLimits.State.CURRENT, "UTC", bad, null);
            assertThat(pacer.assess(limits, NOW).state()).isEqualTo(NO_DATA);
        }
        verifyNoInteractions(db);
    }

    @Test
    void spendingOneOfFourPointsWaitsForAQuarterOfWorkingHoursAndSkipsTheNight() {
        var host = new com.aiassistant.host.HostSchedule("UTC", "10:00", "00:00", Duration.ofMinutes(30));
        var pacer = new SubscriptionPacer(db, 15, Duration.ofMinutes(1), host);
        var start = Instant.parse("2026-12-24T23:00:00Z");
        var reset = start.plusSeconds(24 * 3600);
        var before = new Window(81, reset);
        var after = new Window(82, reset);
        var sample = new Sample(start.plusSeconds(45), "plus", new Window(0, start.plusSeconds(3600)), after, false);
        var charged = new History(false, start.plusSeconds(20), start, null, new Change(before, after));
        var wait = pacer.decide(sample, sample.observedAt(), charged);
        // 13.5 active hours / 4 = 3h22m30s. The first 30 minutes are available tonight.
        assertThat(wait.retryAt()).isEqualTo(Instant.parse("2026-12-25T12:52:30Z"));
    }

    @Test
    void ownerHoursCanSpanMidnightAndAreLocal() {
        var activity = new OwnerActivity(db, "Asia/Tomsk", "22:00", "03:00", Duration.ofMinutes(30));
        assertThat(activity.expected(Instant.parse("2026-12-23T15:00:00Z"))).isTrue();
        assertThat(activity.expected(Instant.parse("2026-12-23T19:59:59Z"))).isTrue();
        assertThat(activity.expected(Instant.parse("2026-12-23T20:00:00Z"))).isFalse();
    }
}
