package com.aiassistant.contracts.reminder;

import java.util.UUID;
import com.aiassistant.contracts.common.Page;
import com.aiassistant.contracts.common.PageRequest;
import com.aiassistant.contracts.tool.ToolExecutionContext;

public interface ReminderService {
    Reminder create(ReminderRequest request, ToolExecutionContext context);
    Page<Reminder> list(UUID ownerId, PageRequest page);
    void cancel(UUID ownerId, UUID reminderId);
}
