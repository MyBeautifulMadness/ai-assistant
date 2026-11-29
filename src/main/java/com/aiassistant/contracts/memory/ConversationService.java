package com.aiassistant.contracts.memory;

import java.util.UUID;
import com.aiassistant.contracts.common.Page;
import com.aiassistant.contracts.common.PageRequest;

public interface ConversationService {
    Conversation create(UUID ownerId, String title);
    Conversation get(UUID ownerId, UUID conversationId);
    Page<Conversation> list(UUID ownerId, PageRequest page);
    Page<StoredMessage> history(UUID ownerId, UUID conversationId, PageRequest page);
}
