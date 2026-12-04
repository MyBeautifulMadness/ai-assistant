package com.aiassistant.integrations.calendar;

import com.aiassistant.agent.DefaultAgent;
import com.aiassistant.agent.DefaultToolExecutor;
import com.aiassistant.agent.DefaultToolRegistry;
import com.aiassistant.config.OwnerIdentity;
import com.aiassistant.contracts.agent.AgentRequest;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.ChatResponse;
import com.aiassistant.contracts.llm.FinishReason;
import com.aiassistant.contracts.llm.Message;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.contracts.llm.ToolCall;
import com.aiassistant.contracts.tool.ToolResult;
import com.aiassistant.support.ContractFakes;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.*;

class CalendarToolsTest {
    private static final String RANGE = """
        {"from":"2026-03-29T00:00:00Z","to":"2026-03-29T23:00:00Z"}
        """;
    private final ObjectMapper json = new ObjectMapper();
    private final OwnerIdentity owner = mock(OwnerIdentity.class);
    private final ExecutionContext execution = execution();
    private HttpServer server;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        when(owner.workspaceFor(execution.getOwnerId())).thenReturn(Optional.of(execution.getWorkspaceId()));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void agentGetsTwoCalendarsThroughRegisteredTools() throws Exception {
        var refreshes = new AtomicInteger();
        var forms = new ConcurrentLinkedQueue<String>();
        var queries = new ConcurrentLinkedQueue<String>();
        server.createContext("/oauth", exchange -> {
            forms.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String token = refreshes.incrementAndGet() == 1 ? "expired" : "valid";
            respond(exchange, 200, "{\"access_token\":\"" + token + "\",\"expires_in\":3600}");
        });
        server.createContext("/events", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            queries.add(query);
            if (!"Bearer valid".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                respond(exchange, 401, "{}");
            } else if (query.contains("pageToken=next")) {
                respond(exchange, 200, """
                    {"timeZone":"Europe/London","items":[
                      {"summary":"Meeting","start":{"dateTime":"2026-03-29T14:00:00+01:00"},
                       "end":{"dateTime":"2026-03-29T14:30:00+01:00"},"htmlLink":"https://calendar.google.com/event?id=1"},
                      {"summary":"At upper bound","start":{"dateTime":"2026-03-29T23:00:00Z"},
                       "end":{"dateTime":"2026-03-30T00:00:00Z"}}
                    ]}
                    """);
            } else {
                respond(exchange, 200, """
                    {"timeZone":"Europe/London","nextPageToken":"next","items":[
                      {"summary":"All-day event","start":{"date":"2026-03-29"},"end":{"date":"2026-03-30"}},
                      {"status":"cancelled"},
                      {"summary":"Outside","start":{"dateTime":"2026-03-28T23:30:00Z"},
                       "end":{"dateTime":"2026-03-29T00:00:00Z"}}
                    ]}
                    """);
            }
        });
        server.createContext("/public", exchange -> respond(exchange, 200, """
            {"england-and-wales":{"events":[
              {"title":"Before","date":"2026-03-28"},
              {"title":"Public event","date":"2026-03-29"},
              {"title":"After","date":"2026-03-30"}
            ]}}
            """));
        var registry = registry("refresh+token");
        var dispatcher = new DefaultToolExecutor(registry, json);
        var calls = List.of(new ToolCall("personal", "personal_calendar_list", RANGE),
            new ToolCall("public", "external_calendar_list", RANGE));
        var llm = ContractFakes.llm(
            new ChatResponse(new Message(Role.ASSISTANT, null, calls, null), FinishReason.TOOL_CALLS, null, "model"),
            new ChatResponse(new Message(Role.ASSISTANT, "Done", List.of(), null), FinishReason.STOP, null, "model"));
        var history = new ArrayList<>(List.of(new Message(Role.USER, "List both calendars", List.of(), null)));
        var context = ContractFakes.context(history);
        doAnswer(invocation -> {
            history.add(invocation.getArgument(0));
            return null;
        }).when(context).append(any(), anyInt(), same(execution));
        var agent = new DefaultAgent(llm, context, registry, dispatcher, json, "model", 8192, 1024, 3);

        assertThat(agent.run(new AgentRequest(execution, "List both calendars")).getAnswer()).isEqualTo("Done");

        var personal = json.readTree(history.get(2).getContent());
        var external = json.readTree(history.get(3).getContent());
        assertThat(personal.path("status").asText()).isEqualTo("SUCCESS");
        assertThat(personal.at("/data/events").size()).isEqualTo(2);
        assertThat(personal.at("/data/events/0/allDay").asBoolean()).isTrue();
        assertThat(personal.at("/data/events/0/end").asText()).isEqualTo("2026-03-30");
        assertThat(personal.at("/data/events/1/title").asText()).isEqualTo("Meeting");
        assertThat(personal.at("/data/events/1/url").asText()).startsWith("https://calendar.google.com/");
        assertThat(external.path("status").asText()).isEqualTo("SUCCESS");
        assertThat(external.at("/data/events").size()).isEqualTo(1);
        assertThat(external.at("/data/events/0/title").asText()).isEqualTo("Public event");
        assertThat(refreshes).hasValue(2);
        assertThat(forms).allSatisfy(form -> assertThat(form).contains("grant_type=refresh_token", "refresh_token=refresh%2Btoken"));
        assertThat(queries).hasSize(3).allSatisfy(query ->
            assertThat(query).contains("singleEvents=true", "timeMin=2026-03-29T00:00:00Z"));
    }

    @Test
    void rejectsForeignOwnerBadRangeAndUnavailableProvider() throws Exception {
        var executor = new DefaultToolExecutor(registry(""), json);
        assertError(executor.execute(new ToolCall("owner", "personal_calendar_list", RANGE), execution()), ErrorCode.ACCESS_DENIED);
        assertError(executor.execute(new ToolCall("config", "personal_calendar_list", RANGE), execution),
            ErrorCode.INTEGRATION_UNAVAILABLE);
        assertError(executor.execute(new ToolCall("range", "external_calendar_list", """
            {"from":"2026-01-01T10:00:00+07:00","to":"2026-03-01T10:00:00+07:00"}
            """), execution), ErrorCode.INVALID_ARGUMENT);
        server.createContext("/public", exchange -> respond(exchange, 503, "{\"secret\":\"provider details\"}"));
        var unavailable = executor.execute(new ToolCall("down", "external_calendar_list", RANGE), execution);
        assertError(unavailable, ErrorCode.INTEGRATION_UNAVAILABLE);
        assertThat(unavailable.getError().isRetryable()).isTrue();
        assertThat(unavailable.getError().getMessage()).doesNotContain("provider details");
    }

    @Test
    void externalCalendarCapsResultsAndAllowsEmptyRanges() throws Exception {
        var feed = json.createObjectNode();
        var events = feed.putObject("england-and-wales").putArray("events");
        for (int i = 0; i < 101; i++) {
            events.addObject().put("title", "Event " + i).put("date", "2026-03-29");
        }
        server.createContext("/public", exchange -> respond(exchange, 200, feed.toString()));
        var executor = new DefaultToolExecutor(registry(""), json);
        var result = executor.execute(new ToolCall("many", "external_calendar_list", RANGE), execution);
        assertThat(result.getData().path("events").size()).isEqualTo(100);
        assertThat(result.isTruncated()).isTrue();
        var empty = executor.execute(new ToolCall("empty", "external_calendar_list", """
            {"from":"2026-04-01T00:00:00Z","to":"2026-04-02T00:00:00Z"}
            """), execution);
        assertThat(empty.getData().path("events").isEmpty()).isTrue();
        assertThat(empty.isTruncated()).isFalse();
    }

    private DefaultToolRegistry registry(String refreshToken) throws Exception {
        var transport = new CalendarHttp(json);
        var google = new GoogleCalendar(transport, uri("/events"), uri("/oauth"), "client", "secret", refreshToken);
        var external = new ExternalCalendar(transport, uri("/public"), "england-and-wales");
        var config = new CalendarTools(json, owner, google, external);
        return new DefaultToolRegistry(List.of(config.personalCalendarList(), config.externalCalendarList()));
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
    }

    private static void respond(HttpExchange exchange, int status, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        try (exchange) {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private static ExecutionContext execution() {
        return new ExecutionContext(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "1".repeat(32),
            UUID.randomUUID(), ".", Instant.now().plusSeconds(40));
    }

    private static void assertError(ToolResult result, ErrorCode expected) {
        assertThat(result.getError().getCode()).isEqualTo(expected);
        assertThat(result.getData()).isNull();
    }
}
