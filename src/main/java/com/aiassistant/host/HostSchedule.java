package com.aiassistant.host;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/** Wall-clock windows in the budget zone. Never changes the system power state. */
@Component
public final class HostSchedule {
    private final ZoneId zone;
    private final LocalTime from;
    private final LocalTime until;
    private final Duration buffer;

    public HostSchedule(@Value("${assistant.budget.zone}") String zone,
            @Value("${assistant.host.from}") String from, @Value("${assistant.host.until}") String until,
            @Value("${assistant.host.buffer}") Duration buffer) {
        this.zone = ZoneId.of(zone);
        this.from = LocalTime.parse(from);
        this.until = LocalTime.parse(until);
        Duration span = Duration.between(this.from, this.until);
        if (!span.isPositive()) span = span.plusDays(1);
        if (buffer.isNegative() || buffer.compareTo(span) >= 0) {
            throw new IllegalArgumentException("HOST_SHUTDOWN_BUFFER must be shorter than the available period");
        }
        this.buffer = buffer;
    }

    public record Window(Instant opens, Instant cutoff, Instant closes) {
        public boolean accepts(Instant now) {
            return !now.isBefore(opens) && now.isBefore(cutoff);
        }
    }

    private Window window(LocalDate day) {
        Instant begin = day.atTime(from).atZone(zone).toInstant();
        Instant end = (until.isAfter(from) ? day : day.plusDays(1)).atTime(until).atZone(zone).toInstant();
        return new Window(begin, end.minus(buffer), end);
    }

    public Window currentOrNext(Instant now) {
        LocalDate day = now.atZone(zone).toLocalDate();
        Window previous = window(day.minusDays(1));
        if (now.isBefore(previous.closes())) return previous;
        Window today = window(day);
        return now.isBefore(today.closes()) ? today : window(day.plusDays(1));
    }

    public Instant nextStart(Instant now) {
        Window w = currentOrNext(now);
        if (w.accepts(now)) return now;
        return now.isBefore(w.opens()) ? w.opens() : currentOrNext(w.closes()).opens();
    }

    public boolean fits(Instant now, Duration estimate) {
        Window window = currentOrNext(now);
        return window.accepts(now) && estimate.toMillis() <= remainingMillis(now);
    }

    public long remainingMillis(Instant now) {
        if (from.equals(until) && buffer.isZero()) return Long.MAX_VALUE;
        Window window = currentOrNext(now);
        return window.accepts(now) ? Duration.between(now, window.closes()).toMillis() : 0;
    }

    public boolean fitsFullWindow(Duration estimate) {
        if (from.equals(until) && buffer.isZero()) return true;
        Duration span = Duration.between(from, until);
        return estimate.compareTo(span.isPositive() ? span : span.plusDays(1)) <= 0;
    }

    private record Slice(Instant begin, Instant end) {
        long millis() { return Duration.between(begin, end).toMillis(); }
    }

    private List<Slice> slices(Instant fromTime, Instant toTime) {
        List<Slice> result = new ArrayList<>();
        LocalDate last = toTime.atZone(zone).toLocalDate();
        for (LocalDate day = fromTime.atZone(zone).toLocalDate().minusDays(1);
                !day.isAfter(last); day = day.plusDays(1)) {
            Window w = window(day);
            Instant start = w.opens().isBefore(fromTime) ? fromTime : w.opens();
            Instant end = w.cutoff().isAfter(toTime) ? toTime : w.cutoff();
            if (start.isBefore(end)) result.add(new Slice(start, end));
        }
        return result;
    }

    public long workingMillis(Instant start, Instant end) {
        return slices(start, end).stream().mapToLong(Slice::millis).sum();
    }

    public Instant afterWork(Instant start, Instant end, long millis) {
        for (var slice : slices(start, end)) {
            if (millis < slice.millis()) return slice.begin().plusMillis(millis);
            millis -= slice.millis();
        }
        return nextStart(end);
    }
}
