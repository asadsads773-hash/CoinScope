package com.stockvision.crypto;

import static com.stockvision.storage.LifecycleTestSupport.activeLifecycle;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.stockvision.storage.CandleHistoryReader;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CryptoMarketDataServiceHistoryTest {
    private static final Instant NOW = Instant.parse("2026-10-09T04:34:56Z");
    private static final String INSTRUMENT = "BTC-USDT";
    private final ObjectMapper mapper = new ObjectMapper();
    private OkxPublicClient client;
    private CandleHistoryReader reader;
    private CryptoCandleHistoryWriter writer;
    private CryptoTickerSnapshotWriter tickerWriter;
    private CryptoMarketDataService service;

    @BeforeEach
    void setUp() {
        client = mock(OkxPublicClient.class);
        reader = mock(CandleHistoryReader.class);
        writer = mock(CryptoCandleHistoryWriter.class);
        tickerWriter = mock(CryptoTickerSnapshotWriter.class);
        service = serviceAt(NOW);
    }

    @ParameterizedTest
    @CsvSource({
            "2026-10-09T04:34:56Z, 1W, 1H, 2026-10-02T04:00:00Z, 169, 3600000",
            "2026-10-09T04:34:56Z, 1M, 4H, 2026-09-09T04:00:00Z, 181, 14400000",
            "2026-10-09T04:34:56Z, 3M, 1D, 2026-07-08T16:00:00Z, 93, 86400000",
            "2026-10-09T04:34:56Z, 1Y, 1D, 2025-10-08T16:00:00Z, 366, 86400000",
            "2026-08-31T04:34:56Z, 1M, 4H, 2026-07-31T04:00:00Z, 187, 14400000",
            "2026-03-31T04:34:56Z, 1M, 4H, 2026-02-28T04:00:00Z, 187, 14400000",
            "2024-03-01T04:34:56Z, 1Y, 1D, 2023-02-28T16:00:00Z, 367, 86400000"
    })
    void initialRangeIncludesBoundaryBucketAndExcludesOlderData(String nowText, String range, String bar,
            String boundaryText, int capacity, long intervalMillis) {
        Instant now = Instant.parse(nowText);
        Instant boundary = Instant.parse(boundaryText);
        Candle included = candle(boundary);
        Candle recent = candle(boundary.plusMillis((capacity - 1L) * intervalMillis));
        Candle tooOld = candle(boundary.minusMillis(intervalMillis));
        service = serviceAt(now);
        when(reader.readDescending(eq(INSTRUMENT), eq(bar), isNull(), anyInt()))
                .thenReturn(List.of(recent, included, tooOld));

        var page = service.getHistoryPage(INSTRUMENT, range, null, null, null, "database");

        assertThat(page.candles()).containsExactly(included, recent);
        verify(reader).readDescending(INSTRUMENT, bar, null, capacity);
        verifyNoInteractions(client, writer, tickerWriter);
    }

    @Test
    void upstreamFailureKeepsOnlySavedCandlesWithinSelectedRange() {
        Candle recent = candle(Instant.parse("2026-10-09T04:00:00Z"));
        Candle stale = candle(Instant.parse("2026-09-01T00:00:00Z"));
        when(reader.readDescending(eq(INSTRUMENT), eq("1H"), isNull(), anyInt()))
                .thenReturn(List.of(recent, stale));
        when(client.get(eq("/api/v5/market/candles"), anyMap()))
                .thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Unavailable"));

        var page = service.getHistoryPage(INSTRUMENT, "1W", null, null, null, "auto");

        assertThat(page.candles()).containsExactly(recent);
        assertThat(page.warning()).isNotBlank();
        assertThat(page.source()).isEqualTo("database");
    }

    @Test
    void upstreamFailureDoesNotPresentOnlyStaleHistoryAsRecentData() {
        when(reader.readDescending(eq(INSTRUMENT), eq("1H"), isNull(), anyInt()))
                .thenReturn(List.of(candle(Instant.parse("2026-09-01T00:00:00Z"))));
        when(client.get(eq("/api/v5/market/candles"), anyMap()))
                .thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Unavailable"));

        var page = service.getHistoryPage(INSTRUMENT, "1W", null, null, null, "auto");

        assertThat(page.candles()).isEmpty();
        assertThat(page.warning()).isNotBlank();
        assertThat(page.nextBefore()).isNull();
    }

    @Test
    void apiGapsCannotFillTheSelectedWeekWithOlderCandles() {
        Instant latest = Instant.parse("2026-10-09T04:00:00Z");
        ArrayNode values = rows(latest, 1, 3_600_000L);
        values.add(rows(Instant.parse("2026-09-01T00:00:00Z"), 1, 3_600_000L).get(0));
        when(reader.readDescending(eq(INSTRUMENT), eq("1H"), isNull(), anyInt())).thenReturn(List.of());
        when(client.get(eq("/api/v5/market/candles"), anyMap())).thenReturn(values);

        var page = service.getHistoryPage(INSTRUMENT, "1W", null, null, null, "auto");

        assertThat(page.candles()).extracting(Candle::datetime).containsExactly(latest.toString());
        assertThat(page.apiCandles()).isEqualTo(1);
    }

    @Test
    void earlierPaginationCanReadBeyondTheInitialRange() {
        long before = Instant.parse("2026-09-02T00:00:00Z").toEpochMilli();
        Candle older = candle(Instant.parse("2026-09-01T00:00:00Z"));
        when(reader.readDescending(INSTRUMENT, "1H", before, 300)).thenReturn(List.of(older));

        var page = service.getHistoryPage(INSTRUMENT, "1W", null, before, 300, "database");

        assertThat(page.candles()).containsExactly(older);
        assertThat(page.nextBefore()).isEqualTo(Instant.parse(older.datetime()).toEpochMilli());
        verifyNoInteractions(client);
    }

    @Test
    void ordinaryPeriodQueriesKeepTheirCountBasedHistory() {
        Candle older = candle(Instant.parse("2026-09-01T00:00:00Z"));
        when(reader.readDescending(INSTRUMENT, "15m", null, 300)).thenReturn(List.of(older));

        var page = service.getHistoryPage(INSTRUMENT, "1M", "15m", null, null, "database");

        assertThat(page.candles()).containsExactly(older);
        verifyNoInteractions(client);
    }

    @Test
    void leapYearWindowFetchesAll367DailyBucketsAcrossTwoApiPages() {
        service = serviceAt(Instant.parse("2024-03-01T04:34:56Z"));
        Instant latest = Instant.parse("2024-02-29T16:00:00Z");
        Instant secondPageStart = latest.minusSeconds(300L * 86_400);
        when(reader.readDescending(INSTRUMENT, "1W", null, 367)).thenReturn(List.of());
        when(client.get(eq("/api/v5/market/candles"), anyMap()))
                .thenReturn(rows(latest, 300, 86_400_000L), rows(secondPageStart, 67, 86_400_000L));

        var page = service.getHistoryPage(INSTRUMENT, "1Y", null, null, null, "auto");

        assertThat(page.candles()).hasSize(367);
        assertThat(page.candles().getFirst().datetime()).isEqualTo("2023-02-28T16:00:00Z");
        assertThat(page.candles().getLast().datetime()).isEqualTo(latest.toString());
        verify(client).get("/api/v5/market/candles", Map.of("instId", INSTRUMENT, "bar", "1D", "limit", "300"));
        verify(client).get("/api/v5/market/candles", Map.of("instId", INSTRUMENT, "bar", "1D", "limit", "67",
                "after", Long.toString(latest.minusSeconds(299L * 86_400).toEpochMilli())));
    }

    @Test
    void removedFiveMinuteRoutesRejectBeforeReadingOrWriting() {
        for (String[] selection : new String[][] {{"1D", null}, {null, "5m"}}) {
            var error = org.junit.jupiter.api.Assertions.assertThrows(ResponseStatusException.class,
                    () -> service.getHistoryPage(INSTRUMENT, selection[0], selection[1], null, null, "auto"));
            assertThat(error.getStatusCode().value()).isEqualTo(400);
        }
        var error = org.junit.jupiter.api.Assertions.assertThrows(ResponseStatusException.class,
                () -> service.importHistoryPage(INSTRUMENT, "5m", null, 100));
        assertThat(error.getStatusCode().value()).isEqualTo(400);
        verifyNoInteractions(client, reader, writer);
    }

    private CryptoMarketDataService serviceAt(Instant now) {
        return new CryptoMarketDataService(client, reader, writer, tickerWriter, activeLifecycle(), Clock.fixed(now, ZoneOffset.UTC));
    }

    private static Candle candle(Instant instant) {
        return new Candle(instant.toString(), BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN,
                "2", "20", true);
    }

    private ArrayNode rows(Instant latest, int count, long intervalMillis) {
        ArrayNode values = mapper.createArrayNode();
        for (int index = 0; index < count; index++) {
            values.add(mapper.createArrayNode().add(Long.toString(latest.minusMillis(index * intervalMillis).toEpochMilli()))
                    .add("10").add("10").add("10").add("10").add("2").add("20").add("20").add("1"));
        }
        return values;
    }
}
