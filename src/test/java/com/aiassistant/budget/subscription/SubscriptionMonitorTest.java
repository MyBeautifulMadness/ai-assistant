package com.aiassistant.budget.subscription;

import com.aiassistant.budget.subscription.SubscriptionLimits.State;
import com.aiassistant.budget.subscription.SubscriptionLimits.Window;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SubscriptionMonitorTest {
    @Test
    void disabledDoesNotOpenAnyConnection() {
        var rpc = mock(CodexLimitsClient.class);
        var db = mock(JdbcTemplate.class);
        var service = new SubscriptionMonitor(rpc, db, "UTC");
        service.start();
        assertThat(service.current().state()).isEqualTo(State.DISABLED);
        verifyNoInteractions(db);
        service.stop();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "BUDGET_TEST_DB_URL", matches = "jdbc:postgresql:.+")
    void sharesRefreshPersistsObservationsAndMarksExpiredOrUnreachableDataStale() throws Exception {
        String schema = "limits_" + UUID.randomUUID().toString().replace("-", "");
        String url = System.getenv("BUDGET_TEST_DB_URL");
        String password = System.getenv("BUDGET_TEST_DB_PASSWORD");
        var admin = new JdbcTemplate(new DriverManagerDataSource(url, "postgres", password));
        admin.execute("CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public");
        admin.execute("CREATE SCHEMA " + schema);
        try {
            var source = new DriverManagerDataSource(url + "?currentSchema=" + schema + ",public", "postgres", password);
            Flyway.configure().dataSource(source).defaultSchema(schema).load().migrate();
            var db = new JdbcTemplate(source);
            var clock = mock(Clock.class);
            Instant start = Instant.parse("2026-12-23T12:00:00Z");
            when(clock.instant()).thenReturn(start);
            var client = mock(CodexLimitsClient.class);
            when(client.enabled()).thenReturn(true);
            var began = new CountDownLatch(1);
            var finish = new CountDownLatch(1);
            when(client.read()).thenAnswer(invocation -> {
                began.countDown();
                if (!finish.await(5, TimeUnit.SECONDS)) throw new IOException("timeout");
                return new CodexLimitsClient.Reading("plus", new Window(5, start.plusSeconds(10)),
                        new Window(74, start.plusSeconds(3600)));
            }).thenThrow(new IOException("private"));
            var service = new SubscriptionMonitor(client, db, "Asia/Tomsk", clock);
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                var result = pool.submit(service::current);
                assertThat(began.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(service.current().state()).isEqualTo(State.LOADING);
                finish.countDown();
                assertThat(result.get().state()).isEqualTo(State.CURRENT);
            }
            assertThat(service.current().getText()).contains("95%", "26%", "19:00:10");
            when(clock.instant()).thenReturn(start.plusSeconds(11));
            assertThat(service.current().state()).isEqualTo(State.STALE);
            verify(client, times(1)).read();
            service.stop();
            var restarted = new SubscriptionMonitor(client, db, "Asia/Tomsk", clock);
            var stale = restarted.current();
            assertThat(stale.state()).isEqualTo(State.STALE);
            assertThat(stale.sample().observedAt()).isEqualTo(start);
            assertThat(stale.getText()).contains("устарели").doesNotContain("private");
            assertThat(db.queryForObject("SELECT count(*) FROM codex_limit_samples", Long.class)).isEqualTo(1);
            restarted.stop();
        } finally {
            admin.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }
}
