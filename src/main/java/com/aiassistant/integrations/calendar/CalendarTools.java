package com.aiassistant.integrations.calendar;

import com.aiassistant.config.OwnerIdentity;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.tool.Tool;
import com.aiassistant.contracts.tool.ToolDefinition;
import com.aiassistant.contracts.tool.ToolExecutionContext;
import com.aiassistant.contracts.tool.ToolResult;
import com.aiassistant.contracts.tool.ToolStatus;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.function.BiFunction;

@Configuration(proxyBeanMethods = false)
class CalendarTools {
    private static final String SCHEMA = """
        {"type":"object","additionalProperties":false,"required":["from","to"],"properties":{
          "from":{"type":"string","description":"Inclusive ISO 8601 date-time with UTC offset"},
          "to":{"type":"string","description":"Exclusive ISO 8601 date-time with UTC offset, within 31 days of from"}
        }}
        """;
    private final ObjectMapper json;
    private final OwnerIdentity owner;
    private final GoogleCalendar google;
    private final ExternalCalendar external;

    CalendarTools(ObjectMapper json, OwnerIdentity owner, GoogleCalendar google, ExternalCalendar external) {
        this.json = json;
        this.owner = owner;
        this.google = google;
        this.external = external;
    }

    @Bean
    Tool personalCalendarList() throws JsonProcessingException {
        return tool("personal_calendar_list", "Read events from the owner's configured Google Calendar",
            (range, context) -> {
                if (owner.workspaceFor(context.getExecution().getOwnerId()).isEmpty()) {
                    throw new ContractException(new ErrorInfo(ErrorCode.ACCESS_DENIED, "Calendar is not available to this owner", false));
                }
                return google.list(range, context.getExecution().getDeadline());
            });
    }

    @Bean
    Tool externalCalendarList() throws JsonProcessingException {
        return tool("external_calendar_list", "Read the public GOV.UK bank holidays calendar",
            (range, context) -> external.list(range, context.getExecution().getDeadline()));
    }

    private Tool tool(String name, String description, BiFunction<CalendarRange, ToolExecutionContext, CalendarPage> fetch)
            throws JsonProcessingException {
        var definition = new ToolDefinition(name, description, json.readTree(SCHEMA));
        return new Tool() {
            @Override
            public ToolDefinition definition() {
                return definition;
            }

            @Override
            public ToolResult execute(JsonNode arguments, ToolExecutionContext context) {
                var range = CalendarRange.parse(arguments.get("from").textValue(), arguments.get("to").textValue());
                var page = fetch.apply(range, context);
                var data = json.createObjectNode();
                data.set("events", json.valueToTree(page.events()));
                return new ToolResult(ToolStatus.SUCCESS, data, null, page.truncated());
            }
        };
    }
}
