package com.aiassistant.config;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Component
class OwnerProvisioning implements ApplicationRunner {
    private final OwnerIdentity identity;
    private final JdbcTemplate db;

    OwnerProvisioning(OwnerIdentity identity, JdbcTemplate db) {
        this.identity = identity;
        this.db = db;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments arguments) {
        UUID owner = identity.ownerId();
        if (owner == null) {
            return;
        }
        UUID workspace = identity.workspaceFor(owner).orElseThrow();
        db.update("INSERT INTO owners (id) VALUES (?) ON CONFLICT DO NOTHING", owner);
        db.update("INSERT INTO workspaces (id, owner_id, label) VALUES (?, ?, 'Default') ON CONFLICT DO NOTHING",
            workspace, owner);
        var storedOwner = db.queryForObject("SELECT owner_id FROM workspaces WHERE id = ?", UUID.class, workspace);
        if (!owner.equals(storedOwner)) {
            throw new IllegalStateException("Configured workspace belongs to a different owner");
        }
        if (identity.cliConfigured()) {
            register(owner, "CLI", owner.toString(), null);
        }
        if (identity.telegramUserId() != null) {
            register(owner, "TELEGRAM", identity.telegramUserId().toString(),
                identity.telegramChatId() == null ? null : identity.telegramChatId().toString());
        }
    }

    private void register(UUID owner, String channel, String subject, String chat) {
        db.update("""
            INSERT INTO channel_identities (owner_id, channel, external_subject, delivery_chat_id)
            VALUES (?, ?, ?, ?)
            ON CONFLICT (owner_id, channel) DO UPDATE SET
                external_subject = EXCLUDED.external_subject, delivery_chat_id = EXCLUDED.delivery_chat_id
            """, owner, channel, subject, chat);
    }
}
