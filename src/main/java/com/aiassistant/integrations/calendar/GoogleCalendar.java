package com.aiassistant.integrations.calendar;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;

import static com.aiassistant.integrations.calendar.CalendarHttp.encode;
import static com.aiassistant.integrations.calendar.CalendarHttp.unavailable;

@Component
class GoogleCalendar {
    private static final String SOURCE = "Google Calendar";
    private final CalendarHttp http;
    private final URI events;
    private final URI tokenEndpoint;
    private final String clientId;
    private final String clientSecret;
    private final String refreshToken;
    private AccessToken cached;

    @Autowired
    GoogleCalendar(CalendarHttp http,
            @Value("${assistant.calendar.google.calendar-id:primary}") String calendarId,
            @Value("${assistant.calendar.google.client-id:}") String clientId,
            @Value("${assistant.calendar.google.client-secret:}") String clientSecret,
            @Value("${assistant.calendar.google.refresh-token:}") String refreshToken) {
        this(http, URI.create("https://www.googleapis.com/calendar/v3/calendars/"
            + encode(calendarId.isBlank() ? "primary" : calendarId).replace("+", "%20") + "/events"),
            URI.create("https://oauth2.googleapis.com/token"), clientId, clientSecret, refreshToken);
    }

    GoogleCalendar(CalendarHttp http, URI events, URI tokenEndpoint, String clientId, String clientSecret,
            String refreshToken) {
        this.http = http;
        this.events = events;
        this.tokenEndpoint = tokenEndpoint;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.refreshToken = refreshToken;
    }

    CalendarPage list(CalendarRange range, Instant deadline) {
        var matches = new ArrayList<CalendarPage.Event>();
        var previousTokens = new HashSet<String>();
        String pageToken = "";
        for (int page = 0; page < 10; page++) {
            var body = fetch(eventsUrl(range, pageToken), deadline);
            var items = body.path("items");
            if (!items.isArray() && !items.isMissingNode()) {
                throw unavailable("Google Calendar returned invalid events", false);
            }
            for (var item : items) {
                if (!"cancelled".equals(item.path("status").asText())) {
                    var event = event(item, body.path("timeZone").asText(), range);
                    if (event != null) {
                        matches.add(event);
                        if (matches.size() > CalendarPage.LIMIT) {
                            return CalendarPage.of(matches, true);
                        }
                    }
                }
            }
            pageToken = body.path("nextPageToken").asText();
            if (pageToken.isEmpty()) {
                return CalendarPage.of(matches, false);
            }
            if (!previousTokens.add(pageToken)) {
                throw unavailable("Google Calendar returned a repeated page token", false);
            }
        }
        return CalendarPage.of(matches, true);
    }

    private JsonNode fetch(URI url, Instant deadline) {
        String token = accessToken(null, deadline);
        var response = http.get(url, token, deadline);
        if (response.status() == 401) {
            response = http.get(url, accessToken(token, deadline), deadline);
        }
        return response.requiredBody("Google Calendar events are unavailable");
    }

    private synchronized String accessToken(String rejectedToken, Instant deadline) {
        if (clientId.isBlank() || refreshToken.isBlank()) {
            throw unavailable("Google Calendar OAuth credentials are not configured", false);
        }
        Instant now = Instant.now();
        if (cached != null && now.isBefore(cached.refreshAt()) && !cached.value().equals(rejectedToken)) {
            return cached.value();
        }
        String form = "grant_type=refresh_token&client_id=" + encode(clientId) + "&refresh_token=" + encode(refreshToken);
        if (!clientSecret.isBlank()) {
            form += "&client_secret=" + encode(clientSecret);
        }
        var response = http.postForm(tokenEndpoint, form, deadline)
            .requiredBody("Google Calendar authorization is unavailable");
        String token = response.path("access_token").asText();
        long seconds = response.path("expires_in").asLong();
        if (!token.matches("[A-Za-z0-9._~+/-]+={0,2}") || seconds <= 0) {
            throw unavailable("Google OAuth returned invalid credentials", false);
        }
        cached = new AccessToken(token, now.plusSeconds(Math.max(0, Math.min(seconds, 86400) - 60)));
        return token;
    }

    private URI eventsUrl(CalendarRange range, String pageToken) {
        Instant floor = range.from().truncatedTo(ChronoUnit.SECONDS);
        Instant end = range.to().truncatedTo(ChronoUnit.SECONDS);
        Instant ceiling = end.equals(range.to()) ? end : end.plusSeconds(1);
        String query = "?singleEvents=true&showDeleted=false&orderBy=startTime&maxResults=101"
            + "&fields=" + encode("timeZone,nextPageToken,items(status,summary,start,end,htmlLink)")
            + "&timeMin=" + encode(floor.toString()) + "&timeMax=" + encode(ceiling.toString());
        return URI.create(events + query + (pageToken.isEmpty() ? "" : "&pageToken=" + encode(pageToken)));
    }

    private static CalendarPage.Event event(JsonNode item, String calendarZone, CalendarRange range) {
        try {
            var start = item.path("start");
            var end = item.path("end");
            String title = item.path("summary").asText("Untitled event");
            String url = safeLink(item.path("htmlLink").asText());
            if (start.hasNonNull("date")) {
                var first = LocalDate.parse(start.path("date").asText());
                var last = LocalDate.parse(end.path("date").asText());
                var zone = ZoneId.of(calendarZone);
                if (!last.isAfter(first)) {
                    throw unavailable("Google Calendar returned an invalid all-day event", false);
                }
                return range.overlaps(first.atStartOfDay(zone).toInstant(), last.atStartOfDay(zone).toInstant())
                    ? new CalendarPage.Event(title, first.toString(), last.toString(), true, SOURCE, url) : null;
            }
            var first = OffsetDateTime.parse(start.path("dateTime").asText());
            var last = OffsetDateTime.parse(end.path("dateTime").asText());
            if (last.isBefore(first)) {
                throw unavailable("Google Calendar returned an invalid event duration", false);
            }
            return range.overlaps(first.toInstant(), last.toInstant())
                ? new CalendarPage.Event(title, first.toString(), last.toString(), false, SOURCE, url) : null;
        } catch (DateTimeException e) {
            throw unavailable("Google Calendar returned an invalid event date", false);
        }
    }

    private static String safeLink(String link) {
        try {
            var uri = URI.create(link);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null
                ? link : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private record AccessToken(String value, Instant refreshAt) {}
}
