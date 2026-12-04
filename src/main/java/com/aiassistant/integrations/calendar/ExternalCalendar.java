package com.aiassistant.integrations.calendar;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Set;

import static com.aiassistant.integrations.calendar.CalendarHttp.unavailable;

@Component
class ExternalCalendar {
    private static final String PUBLIC_PAGE = "https://www.gov.uk/bank-holidays";
    private static final ZoneId LONDON = ZoneId.of("Europe/London");
    private static final Set<String> REGIONS = Set.of("england-and-wales", "scotland", "northern-ireland");
    private final CalendarHttp http;
    private final URI endpoint;
    private final String region;

    @Autowired
    ExternalCalendar(CalendarHttp http, @Value("${assistant.calendar.external.region:england-and-wales}") String region) {
        this(http, URI.create(PUBLIC_PAGE + ".json"), region);
    }

    ExternalCalendar(CalendarHttp http, URI endpoint, String region) {
        this.http = http;
        this.endpoint = endpoint;
        this.region = region;
    }

    CalendarPage list(CalendarRange range, Instant deadline) {
        if (!REGIONS.contains(region)) {
            throw unavailable("External calendar region is invalid", false);
        }
        var feed = http.get(endpoint, null, deadline).requiredBody("GOV.UK calendar is unavailable");
        var entries = feed.path(region).path("events");
        if (!entries.isArray()) {
            throw unavailable("GOV.UK calendar returned invalid events", false);
        }
        var events = new ArrayList<CalendarPage.Event>();
        try {
            for (var entry : entries) {
                LocalDate start = LocalDate.parse(entry.path("date").asText());
                LocalDate end = start.plusDays(1);
                if (range.overlaps(start.atStartOfDay(LONDON).toInstant(), end.atStartOfDay(LONDON).toInstant())) {
                    String title = entry.path("title").asText();
                    if (title.isBlank()) {
                        throw unavailable("GOV.UK calendar returned an event without a title", false);
                    }
                    events.add(new CalendarPage.Event(title, start.toString(), end.toString(), true,
                        "GOV.UK bank holidays / " + region, PUBLIC_PAGE));
                }
            }
        } catch (DateTimeException e) {
            throw unavailable("GOV.UK calendar returned an invalid event date", false);
        }
        events.sort(Comparator.comparing(CalendarPage.Event::start).thenComparing(CalendarPage.Event::title));
        return CalendarPage.of(events, false);
    }
}
