package com.stockvision.storage;

import com.stockvision.crypto.Candle;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TieredCandleStoreReadTest {
    private static final String INSTRUMENT = "BTC-USDT";
    private JdbcTemplate jdbc;
    private ClickHouseCandleClient cold;
    private TieredCandleStore store;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        cold = mock(ClickHouseCandleClient.class);
        var transaction = new TransactionTemplate(mock(PlatformTransactionManager.class));
        store = spy(new TieredCandleStore(jdbc, transaction, mock(MarketStorageSchema.class), cold, 2));
        // Isolate page reads from catalog registration; all data access remains mocked.
        doReturn(1L).when(store).instrument(INSTRUMENT);
        doReturn(1L).when(store).existingInstrument(INSTRUMENT);
        doReturn(1).when(store).interval("1m");
    }

    @Test
    void quantReadSkipsLegacyBrowserRowsAfterMergingBothLayers() {
        StoredCandle browser = row(300_000, 7, "70", 2);
        StoredCandle verified = row(240_000, 5, "50");
        hot(List.of(browser, verified));
        when(cold.read(1, 1, null, 3, null))
                .thenReturn(List.of(row(300_000, 6, "60"), row(180_000, 4, "40", 2)));

        assertThat(store.read(INSTRUMENT, "1m", null, 3, true)).containsExactly(verified.toCandle());
    }

    @Test
    void mergesBothLayersUsingLatestRevisionAndDescendingTime() {
        StoredCandle hotLatest = row(300_000, 7, "70");
        StoredCandle hotOlder = row(240_000, 4, "40");
        StoredCandle coldLatest = row(240_000, 8, "80");
        StoredCandle coldOnly = row(180_000, 3, "30");
        hot(List.of(hotLatest, hotOlder));
        when(cold.read(1, 1, 360_000L, 3, null))
                .thenReturn(List.of(row(300_000, 6, "60"), coldLatest, coldOnly));

        List<Candle> result = store.read(INSTRUMENT, "1m", 360_000L, 3);

        assertThat(result).containsExactly(hotLatest.toCandle(), coldLatest.toCandle(), coldOnly.toCandle());
        verify(jdbc, never()).update(anyString());
    }

    @Test
    void fullHotPageRestrictsColdLookupAndKeepsRequestedPageSize() {
        StoredCandle latest = row(300_000, 7, "70");
        StoredCandle older = row(240_000, 4, "40");
        hot(List.of(latest, older));
        when(cold.read(1, 1, null, 2, 240_000L))
                .thenReturn(List.of(row(300_000, 6, "60"), row(180_000, 3, "30")));

        List<Candle> result = store.read(INSTRUMENT, "1m", null, 2);

        assertThat(result).containsExactly(latest.toCandle(), older.toCandle());
        verify(cold).read(1, 1, null, 2, 240_000L);
    }

    @Test
    void completeHotPageRemainsAvailableWhenColdDatabaseFails() {
        StoredCandle latest = row(300_000, 7, "70");
        StoredCandle older = row(240_000, 4, "40");
        hot(List.of(latest, older));
        when(cold.read(1, 1, null, 2, 240_000L)).thenThrow(new IllegalStateException("Unavailable"));

        assertThat(store.read(INSTRUMENT, "1m", null, 2))
                .containsExactly(latest.toCandle(), older.toCandle());
    }

    @Test
    void partialHotPageDoesNotMisrepresentColdFailureAsEndOfHistory() {
        hot(List.of(row(300_000, 7, "70")));
        when(cold.read(1, 1, null, 2, null)).thenThrow(new IllegalStateException("Unavailable"));

        assertThatThrownBy(() -> store.read(INSTRUMENT, "1m", null, 2))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        exception -> assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }

    @Test
    void confirmedCoverageUnionsMetadataTimesWithoutReadingPrices() {
        when(jdbc.queryForList(eq("SELECT DISTINCT open_time FROM market_candle_hot"
                + " WHERE instrument_id=? AND interval_id=? AND price_basis=0 AND state=2"
                + " AND open_time>=? AND open_time<?"), eq(Long.class), eq(1L), eq(1), eq(120_000L), eq(360_000L)))
                .thenReturn(List.of(180_000L, 240_000L));
        when(cold.confirmedTimes(1L, 1, 120_000L, 360_000L))
                .thenReturn(java.util.Set.of(240_000L, 300_000L));

        assertThat(store.coverage(INSTRUMENT, "1m", 120_000L, 360_000L)).isEqualTo(3);
        verify(jdbc, never()).update(anyString());
    }

    @Test
    void coldCoverageFailureIsPropagatedInsteadOfReportingPartialCoverage() {
        when(jdbc.queryForList(anyString(), eq(Long.class), any(), any(), any(), any()))
                .thenReturn(List.of(180_000L));
        when(cold.confirmedTimes(1L, 1, 120_000L, 360_000L))
                .thenThrow(new IllegalStateException("cold unavailable"));

        assertThatThrownBy(() -> store.coverage(INSTRUMENT, "1m", 120_000L, 360_000L))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("cold unavailable");
    }

    private void hot(List<StoredCandle> rows) {
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<StoredCandle>>any(), any(Object[].class)))
                .thenReturn(rows);
    }

    private static StoredCandle row(long time, long version, String close) {
        return row(time, version, close, 1);
    }

    private static StoredCandle row(long time, long version, String close, int source) {
        BigDecimal price = new BigDecimal(close);
        return new StoredCandle(1, 1, 0, time, price, price, price, price,
                BigDecimal.ONE, BigDecimal.TEN, 2, source, Instant.parse("2020-01-01T00:00:00Z").toEpochMilli(), version);
    }
}
