package com.aiassistant.integrations.reminders;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.common.PageRequest;
import com.aiassistant.contracts.reminder.Recurrence;
import com.aiassistant.contracts.reminder.ReminderRequest;
import com.aiassistant.contracts.reminder.ReminderService;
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

import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.UUID;
import java.util.function.BiFunction;

@Configuration(proxyBeanMethods = false)
class ReminderTools {
    private final ReminderService reminders;
    private final ObjectMapper json;

    ReminderTools(ReminderService reminders, ObjectMapper json) {
        this.reminders = reminders;
        this.json = json;
    }

    @Bean
    Tool createReminder() throws JsonProcessingException {
        return tool("create_reminder", "Schedule a reminder for the owner", """
            {"type":"object","additionalProperties":false,"required":["text","firstAt","zoneId"],"properties":{
              "text":{"type":"string"},
              "firstAt":{"type":"string","description":"Future ISO 8601 date and time with a UTC offset"},
              "zoneId":{"type":"string","description":"IANA time zone such as Asia/Tomsk"},
              "recurrence":{"type":"string","description":"ONCE (default), DAILY, or WEEKLY"}
            }}
            """, (args, context) -> {
                var at = OffsetDateTime.parse(args.get("firstAt").textValue());
                var zone = ZoneId.of(args.get("zoneId").textValue());
                if (!zone.getRules().getOffset(at.toInstant()).equals(at.getOffset())) {
                    throw new ContractException(new ErrorInfo(ErrorCode.INVALID_ARGUMENT,
                        "Date offset does not match the specified time zone", false));
                }
                var request = new ReminderRequest(args.get("text").textValue(), at.toInstant(), zone,
                    Recurrence.valueOf(args.path("recurrence").asText("ONCE")));
                var reminder = reminders.create(request, context);
                var result = json.createObjectNode().put("reminderId", reminder.getId().toString())
                    .put("zoneId", reminder.getZoneId().getId());
                result.set("nextAt", json.valueToTree(reminder.getNextAt()));
                return result;
            });
    }

    @Bean
    Tool listReminders() throws JsonProcessingException {
        return tool("list_reminders", "List reminders belonging to the owner", """
            {"type":"object","additionalProperties":false,"properties":{
              "offset":{"type":"integer","description":"Zero-based offset"},
              "limit":{"type":"integer","description":"Page size from 1 to 100"}
            }}
            """, (args, context) -> json.valueToTree(reminders.list(context.getExecution().getOwnerId(),
                new PageRequest(integer(args, "offset", 0), integer(args, "limit", 20)))));
    }

    @Bean
    Tool cancelReminder() throws JsonProcessingException {
        return tool("cancel_reminder", "Cancel a reminder belonging to the owner", """
            {"type":"object","additionalProperties":false,"required":["reminderId"],
             "properties":{"reminderId":{"type":"string","description":"Reminder UUID"}}}
            """, (args, context) -> {
                UUID id = UUID.fromString(args.get("reminderId").textValue());
                reminders.cancel(context.getExecution().getOwnerId(), id);
                return json.createObjectNode().put("reminderId", id.toString()).put("status", "CANCELLED");
            });
    }

    private Tool tool(String name, String description, String schema,
            BiFunction<JsonNode, ToolExecutionContext, JsonNode> operation) throws JsonProcessingException {
        ToolDefinition definition = new ToolDefinition(name, description, json.readTree(schema));
        return new Tool() {
            @Override
            public ToolDefinition definition() {
                return definition;
            }

            @Override
            public ToolResult execute(JsonNode arguments, ToolExecutionContext context) {
                try {
                    return new ToolResult(ToolStatus.SUCCESS, operation.apply(arguments, context), null, false);
                } catch (DateTimeException | IllegalArgumentException | ArithmeticException e) {
                    throw new ContractException(new ErrorInfo(ErrorCode.INVALID_ARGUMENT, "Invalid reminder arguments", false));
                }
            }
        };
    }

    private static int integer(JsonNode args, String name, int fallback) {
        return args.has(name) ? args.get(name).decimalValue().intValueExact() : fallback;
    }
}
