package com.aiassistant.integrations.calendar;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;

record CalendarRange(Instant from, Instant to) {
    static CalendarRange parse(String from, String to) {
        try {
            var start = OffsetDateTime.parse(from).toInstant();
            var end = OffsetDateTime.parse(to).toInstant();
            if (start.isBefore(end) && Duration.between(start, end).compareTo(Duration.ofDays(31)) <= 0) {
                return new CalendarRange(start, end);
            }
        } catch (DateTimeException ignored) {
            // Return the same validation error for bounds and format.
        }
        throw new ContractException(new ErrorInfo(ErrorCode.INVALID_ARGUMENT,
            "Use ISO date-times with offsets and a positive calendar range of at most 31 days", false));
    }

    boolean overlaps(Instant start, Instant end) {
        if (start.equals(end)) {
            return !start.isBefore(from) && start.isBefore(to);
        }
        return start.isBefore(to) && end.isAfter(from);
    }
}
