package com.aiassistant.host;

import com.aiassistant.budget.subscription.SubscriptionLimits;
import com.aiassistant.budget.subscription.SubscriptionMonitor;
import com.aiassistant.gateway.ModelInfoService;
import com.aiassistant.interfaces.telegram.TelegramClient;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class HostRecoveryTest {
    @Test
    @SuppressWarnings("unchecked")
    void checksServicesAfterTenHourGapEvictsStalePoolAndRetriesFailures() throws Exception {
        var db = mock(JdbcTemplate.class);
        var source = mock(HikariDataSource.class);
        var pool = mock(HikariPoolMXBean.class);
        when(db.getDataSource()).thenReturn(source);
        when(source.isWrapperFor(HikariDataSource.class)).thenReturn(true);
        when(source.unwrap(HikariDataSource.class)).thenReturn(source);
        when(source.getHikariPoolMXBean()).thenReturn(pool);
        when(db.queryForObject("SELECT 1", Integer.class)).thenReturn(1)
                .thenThrow(new IllegalStateException("private")).thenReturn(1);
        var models = mock(ModelInfoService.class);
        when(models.available()).thenReturn(true, false, true);
        ObjectProvider<TelegramClient> provider = mock(ObjectProvider.class);
        var telegram = mock(TelegramClient.class);
        when(provider.getIfAvailable()).thenReturn(telegram);
        when(telegram.reachable()).thenReturn(true, false, true);
        var limits = mock(SubscriptionMonitor.class);
        var good = new SubscriptionLimits(SubscriptionLimits.State.CURRENT, "UTC", null, null);
        var bad = new SubscriptionLimits(SubscriptionLimits.State.UNAVAILABLE, "UTC", null, null);
        when(limits.current()).thenReturn(good, bad, good);
        var host = new HostRecovery(true, "Asia/Tomsk", db, models, provider, limits);
        Instant start = Instant.parse("2026-12-23T17:00:00Z");
        Instant wake = start.plusSeconds(36000);
        host.pulse(start);
        assertThat(host.backgroundReady(start)).isTrue();
        assertThat(host.backgroundReady(wake)).isFalse();
        host.pulse(wake);
        assertThat(host.status().lastGapAt()).isEqualTo(wake);
        assertThat(host.status().getText()).contains("PostgreSQL · DOWN", "Telegram · DOWN", "Codex · DOWN",
                "LiteLLM · DOWN").doesNotContain("private");
        assertThat(host.backgroundReady(wake)).isFalse();
        host.pulse(wake.plusSeconds(10));
        verify(telegram, times(2)).reachable();
        host.pulse(wake.plusSeconds(30));
        assertThat(host.backgroundReady(wake.plusSeconds(31))).isTrue();
        assertThat(host.status().getText()).contains("Telegram · UP", "Codex · UP");
        verify(pool).softEvictConnections();
        verify(limits, times(3)).current();
        host.stop();
    }
}
