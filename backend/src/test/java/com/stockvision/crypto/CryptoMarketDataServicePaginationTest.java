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
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CryptoMarketDataServicePaginationTest {
    private static final Instant NOW = Instant.parse("2026-10-09T04:34:56Z");
    private static final String INSTRUMENT = "BTC-USDT";
    private static final String RECENT_PATH = "/api/v5/market/candles";
    private static final String HISTORY_PATH = "/api/v5/market/history-candles";
    private static final long INTERVAL = 14_400_000L;
    private static final long OLD_BEFORE = NOW.minusMillis(1440L * INTERVAL).toEpochMilli();
    private final ObjectMapper mapper = new ObjectMapper();
    private OkxPublicClient client;
    private CandleHistoryReader reader;
    private CryptoCandleHistoryWriter writer;
    private CryptoMarketDataService service;

    @BeforeEach
    void setUp() {
        client = mock(OkxPublicClient.class);
        reader = mock(CandleHistoryReader.class);
        writer = mock(CryptoCandleHistoryWriter.class);
        service = new CryptoMarketDataService(client, reader, writer, mock(CryptoTickerSnapshotWriter.class), activeLifecycle(),
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void crossing1440CandleBoundaryFetches300RowsInThreeHistoricalRequests() {
        Instant first = Instant.ofEpochMilli(OLD_BEFORE - INTERVAL);
        when(client.get(eq(HISTORY_PATH), anyMap())).thenReturn(
                rows(first, 100), rows(first.minusMillis(100 * INTERVAL), 100),
                rows(first.minusMillis(200 * INTERVAL), 100));

        var page = page(OLD_BEFORE, 300, "auto");

        assertThat(page.candles()).hasSize(300);
        assertThat(page.candles().getFirst().datetime()).isEqualTo(first.minusMillis(299 * INTERVAL).toString());
        assertThat(page.candles().getLast().datetime()).isEqualTo(first.toString());
        assertThat(page.hasMore()).isTrue();
        assertThat(page.source()).isEqualTo("api");
        verify(client).get(HISTORY_PATH, query(100, OLD_BEFORE));
        verify(client).get(HISTORY_PATH, query(100, first.minusMillis(99 * INTERVAL).toEpochMilli()));
        verify(client).get(HISTORY_PATH, query(100, first.minusMillis(199 * INTERVAL).toEpochMilli()));
        verify(writer).upsert(INSTRUMENT, "4H", page.candles());
    }

    @Test
    void lastSavedPageCanContinueIntoUpstreamHistoricalCandles() {
        Instant first = Instant.ofEpochMilli(OLD_BEFORE - INTERVAL);
        when(reader.readDescending(INSTRUMENT, "4H", OLD_BEFORE, 100)).thenReturn(List.of(candle(first)));
        when(client.get(eq(HISTORY_PATH), anyMap())).thenReturn(rows(first, 2));

        var page = page(OLD_BEFORE, 100, "auto");

        assertThat(page.candles()).hasSize(2);
        assertThat(page.nextBefore()).isEqualTo(first.minusMillis(INTERVAL).toEpochMilli());
        assertThat(page.hasMore()).isFalse();
    }

    @Test
    void databaseSourceNeverContactsUpstreamAtTheOldHistoryBoundary() {
        Candle saved = candle(Instant.ofEpochMilli(OLD_BEFORE - INTERVAL));
        when(reader.readDescending(INSTRUMENT, "4H", OLD_BEFORE, 100)).thenReturn(List.of(saved));

        var page = page(OLD_BEFORE, 100, "database");

        assertThat(page.candles()).containsExactly(saved);
        assertThat(page.hasMore()).isFalse();
        verifyNoInteractions(client, writer);
    }

    @Test
    void fullHistoricalPageRemainsNavigableUntilNextPageConfirmsNoRows() {
        Instant first = Instant.ofEpochMilli(OLD_BEFORE - INTERVAL);
        when(client.get(eq(HISTORY_PATH), anyMap())).thenReturn(rows(first, 2), mapper.createArrayNode());

        var firstPage = page(OLD_BEFORE, 2, "auto");
        var emptyPage = page(firstPage.nextBefore(), 2, "auto");

        assertThat(firstPage.hasMore()).isTrue();
        assertThat(emptyPage.candles()).isEmpty();
        assertThat(emptyPage.nextBefore()).isNull();
        assertThat(emptyPage.hasMore()).isFalse();
    }

    @Test
    void confirmedShortHistoricalPageEndsOnlyWhenDatabaseHasNoEarlierRows() {
        Instant first = Instant.ofEpochMilli(OLD_BEFORE - INTERVAL);
        when(client.get(eq(HISTORY_PATH), anyMap())).thenReturn(rows(first, 2));
        long nextBefore = first.minusMillis(INTERVAL).toEpochMilli();
        when(reader.existsBefore(INSTRUMENT, "4H", nextBefore)).thenReturn(true);

        var page = page(OLD_BEFORE, 100, "auto");

        assertThat(page.candles()).hasSize(2);
        assertThat(page.hasMore()).isTrue();
    }

    @Test
    void emptyHistoricalResponseConfirmsNoMoreData() {
        when(client.get(eq(HISTORY_PATH), anyMap())).thenReturn(mapper.createArrayNode());

        var page = page(OLD_BEFORE, 300, "auto");

        assertThat(page.candles()).isEmpty();
        assertThat(page.hasMore()).isFalse();
        assertThat(page.warning()).isNull();
        verify(client).get(HISTORY_PATH, query(100, OLD_BEFORE));
    }

    @Test
    void failedHistoricalReadIsRetryableEvenWithTheLastSavedPage() {
        Instant first = Instant.ofEpochMilli(OLD_BEFORE - INTERVAL);
        when(reader.readDescending(INSTRUMENT, "4H", OLD_BEFORE, 100)).thenReturn(List.of(candle(first)));
        when(client.get(eq(HISTORY_PATH), anyMap()))
                .thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Temporarily unavailable"))
                .thenReturn(rows(first, 2));

        assertThatThrownBy(() -> page(OLD_BEFORE, 100, "auto"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        failure -> assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
        verifyNoInteractions(writer);

        var retry = page(OLD_BEFORE, 100, "auto");
        assertThat(retry.candles()).hasSize(2);
        assertThat(retry.nextBefore()).isLessThan(first.toEpochMilli());
    }

    @Test
    void failureHalfwayThroughHistoricalPageDoesNotPublishPartialDataAsEof() {
        Instant first = Instant.ofEpochMilli(OLD_BEFORE - INTERVAL);
        when(client.get(eq(HISTORY_PATH), anyMap())).thenReturn(rows(first, 100))
                .thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Unavailable"));

        assertThatThrownBy(() -> page(OLD_BEFORE, 300, "auto")).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(writer);
    }

    @Test
    void recentEndpointEmptyPageFallsBackToHistoryInsteadOfClaimingEof() {
        long before = OLD_BEFORE + INTERVAL;
        Instant first = Instant.ofEpochMilli(before - INTERVAL);
        when(client.get(eq(RECENT_PATH), anyMap())).thenReturn(mapper.createArrayNode());
        when(client.get(eq(HISTORY_PATH), anyMap())).thenReturn(rows(first, 2));

        var page = page(before, 300, "auto");

        assertThat(page.candles()).hasSize(2);
        verify(client).get(RECENT_PATH, query(300, before));
        verify(client).get(HISTORY_PATH, query(100, before));
    }

    @Test
    void recentEndpointShortPageCanContinueIntoOlderHistoricalRows() {
        long before = NOW.minusMillis(10 * INTERVAL).toEpochMilli();
        Instant first = Instant.ofEpochMilli(before - INTERVAL);
        when(client.get(eq(RECENT_PATH), anyMap())).thenReturn(rows(first, 1));
        when(client.get(eq(HISTORY_PATH), anyMap())).thenReturn(rows(first.minusMillis(INTERVAL), 2));

        var page = page(before, 3, "auto");

        assertThat(page.candles()).hasSize(3);
        assertThat(page.hasMore()).isTrue();
        verify(client).get(HISTORY_PATH, query(2, first.toEpochMilli()));
    }

    @Test
    void nonAdvancingHistoricalPageFailsRatherThanAppearingToEndHistory() {
        when(client.get(eq(HISTORY_PATH), anyMap())).thenReturn(rows(Instant.ofEpochMilli(OLD_BEFORE), 1));

        assertThatThrownBy(() -> page(OLD_BEFORE, 100, "auto"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        failure -> assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
        verifyNoInteractions(writer);
    }

    @Test
    void initialCachedFallbackPreservesAbilityToRetryOlderHistory() {
        Candle saved = candle(NOW.minusMillis(INTERVAL));
        when(reader.readDescending(INSTRUMENT, "4H", null, 300)).thenReturn(List.of(saved));
        when(client.get(eq(RECENT_PATH), anyMap()))
                .thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Unavailable"));

        var page = service.getHistoryPage(INSTRUMENT, "1M", "4H", null, 300, "auto");

        assertThat(page.candles()).containsExactly(saved);
        assertThat(page.hasMore()).isTrue();
        assertThat(page.warning()).isNotBlank();
    }

    private CryptoMarketDataService.CandleHistoryPage page(long before, int limit, String source) {
        return service.getHistoryPage(INSTRUMENT, "1M", "4H", before, limit, source);
    }

    private Map<String, String> query(int limit, long before) {
        return Map.of("instId", INSTRUMENT, "bar", "4H", "limit", Integer.toString(limit), "after", Long.toString(before));
    }

    private static Candle candle(Instant time) {
        return new Candle(time.toString(), BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN,
                "2", "20", true);
    }

    private ArrayNode rows(Instant first, int count) {
        ArrayNode values = mapper.createArrayNode();
        for (int index = 0; index < count; index++) {
            values.add(mapper.createArrayNode().add(Long.toString(first.minusMillis(index * INTERVAL).toEpochMilli()))
                    .add("10").add("10").add("10").add("10").add("2").add("20").add("20").add("1"));
        }
        return values;
    }
}
