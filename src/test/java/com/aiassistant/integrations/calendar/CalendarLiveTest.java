package com.aiassistant.integrations.calendar;

import com.aiassistant.agent.DefaultToolExecutor;
import com.aiassistant.agent.DefaultToolRegistry;
import com.aiassistant.config.OwnerIdentity;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.ToolCall;
import com.aiassistant.contracts.tool.ToolStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CalendarLiveTest {
    private final ObjectMapper json = new ObjectMapper();
    private final CalendarHttp http = new CalendarHttp(json);

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_PUBLIC_CALENDAR_TESTS", matches = "true")
    void readsOfficialPublicFeedThroughTool() throws Exception {
        var date = LocalDate.now(ZoneOffset.UTC).withMonth(12).withDayOfMonth(24);
        var args = json.createObjectNode().put("from", date.atStartOfDay().atOffset(ZoneOffset.UTC).toString())
            .put("to", date.plusDays(7).atStartOfDay().atOffset(ZoneOffset.UTC).toString());
        var context = execution();
        var tools = new CalendarTools(json, mock(OwnerIdentity.class), null, new ExternalCalendar(http, "england-and-wales"));
        var executor = new DefaultToolExecutor(new DefaultToolRegistry(List.of(tools.externalCalendarList())), json);
        var result = executor.execute(new ToolCall("public", "external_calendar_list", args.toString()), context);
        assertThat(result.getStatus()).as(() -> result.getError() == null ? "" : result.getError().getMessage())
            .isEqualTo(ToolStatus.SUCCESS);
        assertThat(result.getData().path("events").findValuesAsText("title")).anyMatch(title -> title.contains("Christmas Day"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_GOOGLE_CALENDAR_TESTS", matches = "true")
    void readsOwnerEventsFromGoogleThroughTool() throws Exception {
        var env = System.getenv();
        var google = new GoogleCalendar(http, env.getOrDefault("GOOGLE_CALENDAR_ID", "primary"),
            env.getOrDefault("GOOGLE_CALENDAR_CLIENT_ID", ""), env.getOrDefault("GOOGLE_CALENDAR_CLIENT_SECRET", ""),
            env.getOrDefault("GOOGLE_CALENDAR_REFRESH_TOKEN", ""));
        var context = execution();
        var owner = mock(OwnerIdentity.class);
        when(owner.workspaceFor(context.getOwnerId())).thenReturn(Optional.of(context.getWorkspaceId()));
        var tools = new CalendarTools(json, owner, google, null);
        var executor = new DefaultToolExecutor(new DefaultToolRegistry(List.of(tools.personalCalendarList())), json);
        var now = Instant.now();
        var args = json.createObjectNode().put("from", env.getOrDefault("GOOGLE_CALENDAR_SMOKE_FROM", now.toString()))
            .put("to", env.getOrDefault("GOOGLE_CALENDAR_SMOKE_TO", now.plus(7, ChronoUnit.DAYS).toString()));
        var result = executor.execute(new ToolCall("google", "personal_calendar_list", args.toString()), context);
        assertThat(result.getStatus()).as(() -> result.getError() == null ? "" : result.getError().getMessage())
            .isEqualTo(ToolStatus.SUCCESS);
        assertThat(result.getData().path("events").size()).as("Choose a test range that contains an event").isPositive();
    }

    private static ExecutionContext execution() {
        return new ExecutionContext(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "1".repeat(32),
            UUID.randomUUID(), ".", Instant.now().plusSeconds(30));
    }
}
