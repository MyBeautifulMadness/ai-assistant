package com.aiassistant.budget;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.Charset;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.*;

class CbrClientTest {
    private static final LocalDate SUNDAY = LocalDate.of(2026, 12, 20);
    private static final String XML = """
            <?xml version="1.0" encoding="windows-1251"?>
            <ValCurs Date="19.12.2026">
              <Valute><CharCode>EUR</CharCode><Value>99,1000</Value></Valute>
              <Valute><CharCode>USD</CharCode><Name>Доллар США</Name>
                <Nominal>10</Nominal><Value>834,4580</Value></Valute>
            </ValCurs>
            """;

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_CBR_SMOKE", matches = "true")
    void fetchesAnOfficialHistoricalRateOverHttps() throws Exception {
        var quote = new CbrClient().fetch(SUNDAY);
        assertThat(quote.effectiveDate()).isEqualTo(SUNDAY.minusDays(1));
        assertThat(quote.rubPerUsd()).isPositive();
    }

    @Test
    void selectsUsdNormalizesNominalAndKeepsHolidayEffectiveDate() throws Exception {
        var quote = CbrClient.parse(SUNDAY, XML.getBytes(Charset.forName("windows-1251")));
        assertThat(quote.effectiveDate()).isEqualTo(SUNDAY.minusDays(1));
        assertThat(quote.rubPerUsd()).isEqualByComparingTo("83.4458");
    }

    @ParameterizedTest
    @ValueSource(strings = {"USD=GBP", "EUR=USD", "19.12=21.12", "19.12=31.11", ">10<=>0<",
            "834,4580=-1", "834,4580=oops", "<ValCurs=<!DOCTYPE ValCurs><ValCurs"})
    void rejectsUnusableOrAmbiguousResponses(String edit) {
        var parts = edit.split("=", 2);
        var body = XML.replace(parts[0], parts[1]).getBytes(Charset.forName("windows-1251"));
        assertThatThrownBy(() -> CbrClient.parse(SUNDAY, body)).isInstanceOf(IOException.class);
    }
}
