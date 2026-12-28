package com.aiassistant.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Optional;
import java.util.UUID;

@Component
public final class OwnerIdentity {
    private final UUID ownerId;
    private final UUID workspaceId;
    private final byte[] cliToken;
    private final Long telegramUserId;
    private final Long telegramChatId;

    OwnerIdentity(@Value("${assistant.owner.id:}") String owner,
            @Value("${assistant.owner.workspace-id:}") String workspace,
            @Value("${assistant.owner.cli-token:}") String token,
            @Value("${assistant.telegram.user-id:}") String user,
            @Value("${assistant.telegram.chat-id:}") String chat) {
        ownerId = owner.isBlank() ? null : UUID.fromString(owner);
        workspaceId = workspace.isBlank() ? null : UUID.fromString(workspace);
        cliToken = token.isBlank() ? null : token.getBytes(StandardCharsets.UTF_8);
        telegramUserId = telegramId(user);
        telegramChatId = telegramId(chat);
        if ((ownerId == null) != (workspaceId == null)
                || ownerId == null && (cliToken != null || telegramUserId != null || telegramChatId != null)) {
            throw new IllegalArgumentException("Configure both OWNER_ID and WORKSPACE_ID for channel access");
        }
        if (cliToken != null && !token.matches("[A-Za-z0-9._~+/-]{32,512}={0,2}")) {
            throw new IllegalArgumentException("CLI_TOKEN must be a bearer token with at least 32 characters");
        }
    }

    public Optional<UUID> authenticateCli(String authorization) {
        if (cliToken == null || authorization == null || authorization.length() > 521
                || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return Optional.empty();
        }
        byte[] supplied = authorization.substring(7).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(cliToken, supplied) ? Optional.of(ownerId) : Optional.empty();
    }

    public Optional<UUID> authenticateTelegram(long userId, long chatId, String chatType) {
        return "private".equals(chatType) && isTelegramDestination(chatId)
                && telegramUserId != null && telegramUserId == userId ? Optional.of(ownerId) : Optional.empty();
    }

    private boolean isTelegramDestination(long chatId) {
        return telegramUserId != null && chatId == telegramDestination();
    }

    UUID ownerId() { return ownerId; }
    public Optional<UUID> configuredOwner() { return Optional.ofNullable(ownerId); }
    public Optional<UUID> workspaceFor(UUID owner) {
        return owner.equals(ownerId) ? Optional.of(workspaceId) : Optional.empty();
    }
    boolean cliConfigured() { return cliToken != null; }
    Long telegramUserId() { return telegramUserId; }
    Long telegramChatId() { return telegramChatId; }

    public UUID telegramOwner() {
        if (telegramUserId == null) {
            throw new IllegalStateException("TELEGRAM_USER_ID is required when Telegram is enabled");
        }
        return ownerId;
    }

    public long telegramDestination() {
        return telegramChatId == null ? telegramUserId : telegramChatId;
    }

    private static Long telegramId(String value) {
        if (value.isBlank()) {
            return null;
        }
        long id = Long.parseLong(value);
        if (id <= 0) {
            throw new IllegalArgumentException("Telegram expects a positive private-chat or user ID");
        }
        return id;
    }
}
