package com.aiassistant.interfaces.api.dto;

import java.time.Instant;

public record ConversationView(long number, String title, Instant createdAt) {}
