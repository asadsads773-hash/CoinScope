package com.stockvision.crypto;

import static com.stockvision.storage.LifecycleTestSupport.activeLifecycle;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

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

class CryptoWeeklyCandlesTest {
    private static final Instant NOW = Instant.parse("2026-10-09T04:34:56Z");
    private static final Instant MONDAY = Instant.parse("2026-10-04T16:00:00Z");
    private static final long WEEK = 604_800_000L;
    private final ObjectMapper json = new ObjectMapper();
    private OkxPublicClient client;
    private CandleHistoryReader reader;
    private CryptoCandleHistoryWriter writer;
    private CryptoTickerSnapshotWriter tickerWriter;
    private CryptoMarketDataService service;

    @BeforeEach void setUp() {
        client = mock(OkxPublicClient.class); reader = mock(CandleHistoryReader.class);
        writer = mock(CryptoCandleHistoryWriter.class); tickerWriter = mock(CryptoTickerSnapshotWriter.class);
        service = new CryptoMarketDataService(client, reader, writer, tickerWriter, activeLifecycle(), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test void explicitWeeklyBarReadsAndPersistsRealWeeklyCandlesWithCountBasedWindow() {
        when(client.get(eq("/api/v5/market/candles"), anyMap())).thenReturn(rows(MONDAY, 300));
        var page = service.getHistoryPage("BTC-USDT", "1W", "1W", null, null, "auto");
        assertThat(page.bar()).isEqualTo("1W"); assertThat(page.candles()).hasSize(300);
        assertThat(page.candles().getFirst().datetime()).isEqualTo(MONDAY.minusMillis(299 * WEEK).toString());
        assertThat(page.candles().getLast().datetime()).isEqualTo(MONDAY.toString());
        verify(reader).readDescending("BTC-USDT", "1W", null, 300);
        verify(client).get("/api/v5/market/candles", Map.of("instId", "BTC-USDT", "bar", "1W", "limit", "300"));
        verify(writer).upsert("BTC-USDT", "1W", page.candles());
    }

    @Test void weeklyPaginationUsesExclusiveOldestCursorAndCanContinueFromRecentToHistory() {
        Instant newest = MONDAY.minusMillis(WEEK);
        when(client.get(eq("/api/v5/market/candles"), anyMap())).thenReturn(rows(newest, 2));
        when(client.get(eq("/api/v5/market/history-candles"), anyMap())).thenReturn(rows(newest.minusMillis(2 * WEEK), 2));
        var page = service.getHistoryPage("BTC-USDT", "1M", "1W", MONDAY.toEpochMilli(), 4, "auto");
        assertThat(page.candles()).hasSize(4); assertThat(page.hasMore()).isTrue();
        assertThat(page.nextBefore()).isEqualTo(newest.minusMillis(3 * WEEK).toEpochMilli());
        assertThat(page.candles()).allMatch(value -> Instant.parse(value.datetime()).isBefore(MONDAY));
        verify(client).get("/api/v5/market/history-candles", Map.of("instId", "BTC-USDT", "bar", "1W", "limit", "2",
                "after", Long.toString(newest.minusMillis(WEEK).toEpochMilli())));
    }

    @Test void weeklyLookbackRangeStillMeansOneWeekOfHourlyCandles() {
        var page = service.getHistoryPage("BTC-USDT", "1W", null, null, null, "database");
        assertThat(page.bar()).isEqualTo("1H");
        verify(reader).readDescending("BTC-USDT", "1H", null, 169);
        verifyNoInteractions(client, writer);
    }

    @Test void utcMondayWeeklyRowsAreRejectedBeforeAnyPersistence() {
        when(client.get(eq("/api/v5/market/candles"), anyMap()))
                .thenReturn(rows(Instant.parse("2026-10-05T00:00:00Z"), 1));
        assertThatThrownBy(() -> service.getHistoryPage("BTC-USDT", "1M", "1W", null, 1, "auto"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        value -> assertThat(value.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
        verifyNoInteractions(writer);
    }

    @Test void malformedSavedWeeklyRowsAreNotPresentedAsCorrectWeeklyHistory() {
        when(reader.readDescending("BTC-USDT", "1W", null, 300)).thenReturn(List.of(
                new Candle("2026-10-05T00:00:00Z", BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, "1", "1", true)));
        assertThatThrownBy(() -> service.getHistoryPage("BTC-USDT", "1M", "1W", null, null, "database"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        value -> assertThat(value.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
        verifyNoInteractions(client, writer);
    }

    @Test void weeklyRequestsKeepLimitCursorAndBarValidation() {
        assertBadRequest(() -> service.getHistoryPage("BTC-USDT", "1M", "1W", 0L, 100, "auto"));
        assertBadRequest(() -> service.getHistoryPage("BTC-USDT", "1M", "1W", null, 301, "auto"));
        assertBadRequest(() -> service.getHistoryPage("BTC-USDT", "1M", "1Wutc", null, 100, "auto"));
        assertBadRequest(() -> service.getHistoryPage("BTC-USDT", "1M", "1w", null, 100, "auto"));
        verifyNoInteractions(client, reader, writer);
    }

    @Test void archiveAcceptsBeijingWeeklyOpenAndPreservesInternalMinuteCompatibility() {
        var weekly = new CryptoMarketDataService.StreamCandle("BTC-USDT", "1W", rows(MONDAY, 1).get(0));
        var minute = new CryptoMarketDataService.StreamCandle("BTC-USDT", "15m", rows(Instant.parse("2026-10-09T04:30:00Z"), 1).get(0));
        var result = service.saveStreamData(new CryptoMarketDataService.StreamBatch(List.of(), List.of(weekly, minute)));
        assertThat(result).isEqualTo(Map.of("tickers", 0, "candles", 2));
        verify(writer).upsertLive(eq("BTC-USDT"), eq("1W"), argThat(values -> values.size() == 1
                && values.getFirst().datetime().equals(MONDAY.toString())));
        verify(writer).upsertLive(eq("BTC-USDT"), eq("15m"), argThat(values -> values.size() == 1));
        verifyNoInteractions(client, reader);
    }

    @Test void archiveRejectsUtcMondayWeeklyOpenWithoutPartialWrites() {
        var invalid = new CryptoMarketDataService.StreamCandle("BTC-USDT", "1W", rows(Instant.parse("2026-10-05T00:00:00Z"), 1).get(0));
        assertBadRequest(() -> service.saveStreamData(new CryptoMarketDataService.StreamBatch(List.of(), List.of(invalid))));
        verifyNoInteractions(client, reader, writer, tickerWriter);
    }

    private static void assertBadRequest(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
                value -> assertThat(value.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
    }
    private ArrayNode rows(Instant first, int count) {
        ArrayNode result = json.createArrayNode();
        for (int index = 0; index < count; index++) result.add(json.createArrayNode()
                .add(Long.toString(first.minusMillis(index * WEEK).toEpochMilli()))
                .add("10").add("10").add("10").add("10").add("2").add("20").add("20").add("1"));
        return result;
    }
}
