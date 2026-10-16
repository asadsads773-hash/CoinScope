package com.stockvision.crypto;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.stockvision.storage.CandleHistoryReader;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.web.server.ResponseStatusException;

class TechnicalOutlookServiceTest {
    private Instant now;
    private OkxPublicClient client;
    private CandleHistoryReader reader;
    private CryptoCandleHistoryWriter writer;
    private CryptoMarketDataService market;
    private JdbcTemplate jdbc;
    private TechnicalOutlookService service;
    private final ObjectMapper mapper = new ObjectMapper();
    @BeforeEach void setup() {
        now = Instant.parse("2026-10-11T03:00:00Z");
        client = mock(OkxPublicClient.class); reader = mock(CandleHistoryReader.class);
        writer = mock(CryptoCandleHistoryWriter.class); market = mock(CryptoMarketDataService.class); jdbc = mock(JdbcTemplate.class);
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return now; }
        };
        service = new TechnicalOutlookService(client, reader, writer, market, jdbc, clock);
        when(reader.readDescending(anyString(), eq("1D"), isNull(), eq(201))).thenReturn(List.of());
        when(jdbc.query(anyString(), any(RowMapper.class), anyString())).thenReturn(List.of());
        when(market.getTicker(anyString())).thenAnswer(call -> ticker(call.getArgument(0), "300", now));
        when(client.get(anyString(), anyMap())).thenReturn(rows(200, false));
    }
    @Test void fetchesConfirmedDailyBarsAndCachesIndicatorsWhileComparingCurrentPublicPrice() {
        var first = service.getOutlook(" btc-usdt ");
        assertEquals("BTC-USDT", first.instId()); assertEquals("1D", first.timeframe());
        assertEquals("READY", first.status()); assertEquals(200, first.barCount());
        assertEquals("BULLISH", first.bias());
        assertEquals("2026-10-10T16:00:00Z", first.candleCloseTime());
        assertEquals(now.toString(), first.priceTime());
        now = now.plusSeconds(31);
        when(market.getTicker("BTC-USDT")).thenReturn(ticker("BTC-USDT", "50", now));
        var second = service.getOutlook("BTC-USDT");
        assertEquals(new BigDecimal("50"), second.price()); assertEquals("NEUTRAL", second.bias());
        assertTrue(second.maSummary().contains("阻力参考"));
        assertEquals(first.indicators(), second.indicators());
        verify(client, times(1)).get("/api/v5/market/candles", Map.of("instId", "BTC-USDT", "bar", "1D", "limit", "201"));
        verify(market, times(2)).getTicker("BTC-USDT");
        verify(writer).upsert(eq("BTC-USDT"), eq("1D"), argThat(values -> values.size() == 201));
    }
    @Test void realRestSnapshotAvoidsAnotherPublicTickerCallAndUnconfirmedDailySpikeIsExcluded() {
        when(jdbc.query(anyString(), any(RowMapper.class), eq("BTC-USDT")))
                .thenReturn(List.of(new TechnicalOutlookService.Quote(new BigDecimal("299"), now)));
        var value = service.getOutlook("BTC-USDT");
        assertEquals(200, value.barCount()); assertEquals(275.5, value.indicators().ma50().doubleValue(), 1e-8);
        verifyNoInteractions(market);
    }
    @Test void newestClosedDailyGapDisablesAllIndicatorsRatherThanUsingOldAnalysis() {
        when(client.get(anyString(), anyMap())).thenReturn(rows(200, true));
        var value = service.getOutlook("BTC-USDT-SWAP");
        assertEquals("INSUFFICIENT_DATA", value.status()); assertNull(value.indicators().ma120());
        assertTrue(value.warning().contains("缺口")); assertTrue(value.summary().contains("暂不输出"));
    }
    @Test void newListingReportsItsActualHistoryWithoutBorrowingAnotherMarketsValues() {
        when(client.get(anyString(), argThat(query -> "QQQ-USDT-SWAP".equals(query.get("instId")))))
                .thenReturn(rows(60, false));
        var value = service.getOutlook("QQQ-USDT-SWAP");
        assertEquals("INSUFFICIENT_DATA", value.status()); assertEquals(60, value.barCount());
        assertNull(value.indicators().ma120()); assertNotNull(value.indicators().ma50());
        service.getOutlook("XAU-USDT-SWAP");
        verify(client).get("/api/v5/market/candles", Map.of("instId", "XAU-USDT-SWAP", "bar", "1D", "limit", "201"));
    }
    @Test void missingOrFutureQuoteDoesNotProduceAdviceUsingAStaleCandleCloseAsPrice() {
        when(market.getTicker(anyString())).thenReturn(ticker("BTC-USDT", "300", now.minusSeconds(31)));
        var value = service.getOutlook("BTC-USDT");
        assertNull(value.price()); assertNull(value.priceTime()); assertEquals("INSUFFICIENT_DATA", value.status());
        assertTrue(value.warning().contains("行情"));
    }
    @Test void cachedIndicatorsExpireAtShanghaiMidnightEvenIfTenMinutesHaveNotElapsed() {
        now = Instant.parse("2026-10-10T15:59:55Z");
        when(client.get(anyString(), anyMap())).thenAnswer(call -> rows(200, false));
        service.getOutlook("BTC-USDT"); now = now.plusSeconds(10); service.getOutlook("BTC-USDT");
        verify(client, times(2)).get(anyString(), anyMap());
    }
    @Test void publicFailureMayUseCompleteFreshStoredDailyBarsButCannotHideGaps() {
        when(client.get(anyString(), anyMap())).thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY));
        when(reader.readDescending(eq("ETH-USDT"), eq("1D"), isNull(), eq(201))).thenReturn(candles(200));
        var value = service.getOutlook("ETH-USDT");
        assertEquals("READY", value.status()); assertTrue(value.warning().contains("已保存"));
        verifyNoInteractions(writer);
    }
    @Test void repeatedConcurrentRequestsForOneMarketShareThePublicDailyFetch() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new ArrayList<java.util.concurrent.Future<TechnicalOutlook>>();
            for (int i = 0; i < 8; i++) tasks.add(executor.submit(() -> { gate.await(); return service.getOutlook("BTC-USDT"); }));
            gate.countDown();
            for (var task : tasks) assertEquals("READY", task.get().status());
        }
        verify(client, times(1)).get(anyString(), anyMap()); verify(market, times(1)).getTicker("BTC-USDT");
    }
    @Test void cacheAndLockStorageStayBoundedWhenManyMarketsAreQueried() {
        for (int i = 0; i < 130; i++) service.getOutlook("TEST" + i + "-USDT");
        service.getOutlook("TEST0-USDT");
        verify(client, times(2)).get(anyString(), argThat(query -> "TEST0-USDT".equals(query.get("instId"))));
    }
    @Test void invalidOrRemovedInstrumentsAreRejectedBeforePublicOrDatabaseRequests() {
        assertThrows(ResponseStatusException.class, () -> service.getOutlook("BTC-USDT/../"));
        assertThrows(ResponseStatusException.class, () -> service.getOutlook("SOL-USDT"));
        verifyNoInteractions(client, reader, writer, jdbc, market);
    }
    private ArrayNode rows(int closedCount, boolean gap) {
        ArrayNode rows = mapper.createArrayNode();
        long current = Math.floorDiv(now.toEpochMilli() + 8 * 3600000L, 86400000L) * 86400000L - 8 * 3600000L;
        rows.add(row(current, 1000000, false));
        for (int i = closedCount - 1; i >= 0; i--) {
            if (gap && i == closedCount - 2) continue;
            rows.add(row(current - (closedCount - i) * 86400000L, 101 + i, true));
        }
        return rows;
    }
    private ArrayNode row(long at, double price, boolean confirmed) {
        ArrayNode row = mapper.createArrayNode(); row.add(Long.toString(at));
        for (int j = 0; j < 4; j++) row.add(Double.toString(price));
        row.add("10").add("10").add("100").add(confirmed ? "1" : "0"); return row;
    }
    private List<Candle> candles(int count) {
        var rows = rows(count, false); var parsed = new java.util.TreeMap<String, Candle>();
        CryptoMarketDataService.addCandles(parsed, rows);
        return parsed.values().stream().filter(value -> value.confirmed()).toList().reversed();
    }
    private CryptoTicker ticker(String instId, String price, Instant at) {
        return new CryptoTicker(instId, "Test", instId.split("-")[0], "USDT", "OKX", at.toString(),
                new BigDecimal(price), null, null, null, null, null, null, null, null);
    }
}
