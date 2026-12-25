package com.aiassistant.context;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class ContextReportTest {
    @ParameterizedTest
    @CsvSource({
            "0, 0, ZERO, 'прочитано 0, записано 0'",
            "0, 1200, WRITE_ONLY, 'записано 1 200 токенов, попадания нет'",
            "1200, 0, HIT, 'есть попадание'",
            "1200, 100, HIT, 'есть попадание · запись 100'",
            "1200, , HIT, 'есть попадание'",
            "0, , PARTIAL, 'запись неизвестна'",
            ", 42, PARTIAL, 'чтение неизвестно · запись 42'",
            ", , UNKNOWN, 'шлюз не передал счётчики'"
    })
    void showsOnlyConfirmedCacheActivity(Long read, Long write, ContextReport.CacheStatus status, String description) {
        var call = new ContextReport.LastCall(Instant.EPOCH, "Sol", 2100L, 7L, read, write, null);
        var totals = new ContextReport.Totals(1, 1, 2100, 7, 0,
                read == null ? 0 : 1, read == null ? 0 : 2100, read == null ? 0 : read,
                read != null && read > 0 ? 1 : 0, write == null ? 0 : 1, write == null ? 0 : write, 0, null);
        assertThat(call.getCacheStatus()).isEqualTo(status);
        assertThat(new ContextReport(1, "UTC", call, totals).getText()).contains(description);
    }
}
