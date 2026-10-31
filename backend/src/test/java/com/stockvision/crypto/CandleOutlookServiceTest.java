package com.stockvision.crypto;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class CandleOutlookServiceTest {
    private static final Instant NOW = Instant.parse("2026-10-10T06:37:10Z");
    private final ObjectMapper mapper = new ObjectMapper();
    private Instant now;
    private Clock clock;
    private OkxPublicClient client;
    private CandleOutlookService service;
    private List<ArrayNode> rows;

    @BeforeEach void setUp() {
        now = NOW;
        clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return now; }
        };
        client = mock(OkxPublicClient.class); service = new CandleOutlookService(client, clock);
        seed(NOW, "15m", 200);
    }

    @Test void historicalAnalysisUsesOnlySelectedCloseAndSendsBoundedEarlierThanCutoffPages() {
        Instant asOf = NOW.minusSeconds(86400);
        seed(asOf, "15m", 200);
        var value = service.getOutlook(" btc-usdt-swap ", "15m", asOf.toString());
        assertEquals("BTC-USDT-SWAP", value.instId()); assertEquals("15m", value.timeframe());
        assertEquals("READY", value.status()); assertEquals("BULLISH", value.bias()); assertEquals(200, value.barCount());
        assertEquals(new BigDecimal("300"), value.price()); assertEquals(asOf.toString(), value.asOf());
        assertEquals("2026-10-09T06:15:00Z", value.candleOpenTime());
        assertEquals("2026-10-09T06:30:00Z", value.candleCloseTime()); assertEquals(value.candleCloseTime(), value.priceTime());
        assertEquals(275.5, value.indicators().ma50().doubleValue(), 1e-8);
        assertTrue(value.summary().contains("15 分钟 K 线")); assertTrue(value.summary().contains("所选时点技术面"));
        assertFalse(value.summary().contains("日线")); assertFalse(value.summary().contains("最新价格"));
        assertTrue(value.candles().stream().allMatch(candle -> Boolean.TRUE.equals(candle.confirmed())
                && !Instant.parse(candle.datetime()).plusSeconds(900).isAfter(asOf)));
        verify(client).get("/api/v5/market/history-candles", Map.of("instId", "BTC-USDT-SWAP", "bar", "15m",
                "limit", "100", "after", Long.toString(asOf.toEpochMilli())));
        verify(client, times(2)).get(eq("/api/v5/market/history-candles"), anyMap());
        verify(client, never()).get(eq("/api/v5/market/ticker"), anyMap());
    }

    @Test void providerCurrentAndFutureSpikesCannotChangeHistoricalPriceOrIndicators() {
        var baseline = service.getOutlook("BTC-USDT", "15m", NOW.toString());
        service = new CandleOutlookService(client, clock);
        doAnswer(invocation -> {
            Map<String, String> query = invocation.getArgument(1);
            ArrayNode result = page(query);
            if (query.get("after").equals(Long.toString(NOW.toEpochMilli()))) {
                long boundary = boundary(NOW, "15m");
                result.set(98, row(boundary, 99999999, false));
                result.set(99, row(boundary + 900_000, 88888888, true));
            }
            return result;
        }).when(client).get(anyString(), anyMap());
        var value = service.getOutlook("BTC-USDT", "15m", NOW.toString());
        assertEquals(baseline.indicators(), value.indicators()); assertEquals(baseline.price(), value.price());
        assertEquals(baseline.bias(), value.bias()); assertEquals(200, value.barCount());
        assertTrue(value.candles().stream().noneMatch(candle -> candle.close().compareTo(BigDecimal.valueOf(1000000)) > 0));
    }

    @Test void exactCutoffIncludesCandleClosingAtThatInstantAndOffsetTimezoneDenotesSameInstant() {
        Instant asOf = Instant.parse("2026-10-09T06:30:00Z"); seed(asOf, "15m", 200);
        var value = service.getOutlook("ETH-USDT-SWAP", "15m", "2026-10-09T14:30:00+08:00");
        assertEquals(asOf.toString(), value.asOf()); assertEquals(asOf.toString(), value.candleCloseTime());
        assertEquals("2026-10-09T06:15:00Z", value.candleOpenTime()); assertEquals(200, value.barCount());
    }

    @Test void dailyWindowClosesAtShanghaiMidnightRatherThanUtcMidnight() {
        Instant asOf = Instant.parse("2026-10-08T16:00:00Z"); seed(asOf, "1D", 200);
        var value = service.getOutlook("XAU-USDT-SWAP", "1D", asOf.toString());
        assertEquals("2026-10-07T16:00:00Z", value.candleOpenTime()); assertEquals(asOf.toString(), value.candleCloseTime());
        assertTrue(value.candles().stream().allMatch(candle -> Math.floorMod(Instant.parse(candle.datetime()).toEpochMilli() + 28_800_000L, 86_400_000L) == 0));
        Instant earlier = asOf.minusMillis(1); seed(earlier, "1D", 200);
        var beforeMidnight = service.getOutlook("XAU-USDT-SWAP", "1D", earlier.toString());
        assertEquals("2026-10-07T16:00:00Z", beforeMidnight.candleCloseTime());
    }

    @ParameterizedTest @ValueSource(strings = {"1m", "5m", "15m", "1H", "4H", "1D", "1W"})
    void everySupportedPeriodReportsItsActualClosedWindow(String bar) {
        seed(NOW, bar, 200);
        var value = service.getOutlook("BTC-USDT", bar, NOW.toString());
        assertEquals("READY", value.status()); assertEquals(bar, value.timeframe());
        assertEquals(Instant.ofEpochMilli(boundary(NOW, bar)).toString(), value.candleCloseTime());
        if ("4H".equals(bar)) assertEquals("READY", value.tradePlan().status());
        else assertNull(value.tradePlan());
    }

    @Test void weeklyOutlookClosesExactlyAtMondayMidnightInBeijing() {
        Instant monday = Instant.parse("2026-10-04T16:00:00Z"); seed(monday, "1W", 200);
        var atClose = service.getOutlook("BTC-USDT", "1W", "2026-10-05T00:00:00+08:00");
        assertEquals("READY", atClose.status()); assertEquals("2026-09-27T16:00:00Z", atClose.candleOpenTime());
        assertEquals(monday.toString(), atClose.candleCloseTime()); assertNull(atClose.tradePlan());
        assertTrue(atClose.summary().contains("周 K 线")); assertFalse(atClose.summary().contains("日线"));
        assertTrue(atClose.candles().stream().allMatch(candle -> Instant.parse(candle.datetime()).atOffset(ZoneOffset.ofHours(8))
                .getDayOfWeek() == java.time.DayOfWeek.MONDAY));
        Instant before = monday.minusMillis(1); seed(before, "1W", 200);
        var beforeClose = service.getOutlook("BTC-USDT", "1W", before.toString());
        assertEquals("2026-09-27T16:00:00Z", beforeClose.candleCloseTime());
        verify(client, never()).get(eq("/api/v5/market/ticker"), anyMap());
    }

    @Test void weeklyWindowRequiresEnoughContinuousClosedCandlesAndRejectsUtcMondayAlignment() {
        seed(NOW, "1W", 60);
        var shortHistory = service.getOutlook("QQQ-USDT-SWAP", "1W", NOW.toString());
        assertEquals("INSUFFICIENT_DATA", shortHistory.status()); assertEquals(60, shortHistory.barCount());
        assertNull(shortHistory.indicators().ma120()); assertNull(shortHistory.tradePlan());
        seed(NOW, "1W", 200); rows.remove(80);
        var gap = service.getOutlook("ETH-USDT", "1W", NOW.toString());
        assertEquals("INSUFFICIENT_DATA", gap.status()); assertNull(gap.indicators().ma50());
        seed(NOW, "1W", 200);
        long invalid = Instant.parse("2026-09-28T00:00:00Z").toEpochMilli();
        rows.get(0).set(0, mapper.getNodeFactory().textNode(Long.toString(invalid)));
        var failure = assertThrows(ResponseStatusException.class, () -> service.getOutlook("BTC-USDT", "1W", NOW.toString()));
        assertEquals(502, failure.getStatusCode().value());
    }

    @Test void weeklyCacheExpiresAtTheNextBeijingMondayBoundary() {
        now = Instant.parse("2026-10-04T15:59:50Z"); seed(now, "1W", 200);
        var before = service.getOutlook("BTC-USDT", "1W", null);
        assertEquals("2026-09-27T16:00:00Z", before.candleCloseTime());
        now = now.plusSeconds(5);
        assertEquals(before.updatedAt(), service.getOutlook("BTC-USDT", "1W", null).updatedAt());
        verify(client, times(2)).get(anyString(), anyMap());
        now = Instant.parse("2026-10-04T16:00:00Z"); seed(now, "1W", 200);
        assertEquals(now.toString(), service.getOutlook("BTC-USDT", "1W", null).candleCloseTime());
        verify(client, times(4)).get(anyString(), anyMap());
    }

    @Test void fourHourTradePlanUsesHistoricalClosedWindowAndCannotReadCurrentOrFutureSpikes() {
        Instant asOf = NOW.minusSeconds(86_400); seed(asOf, "4H", 200);
        var baseline = service.getOutlook("BTC-USDT-SWAP", "4H", asOf.toString());
        assertEquals("READY", baseline.tradePlan().status());
        assertEquals(baseline.price(), baseline.tradePlan().referencePrice());
        assertEquals(baseline.candleCloseTime(), baseline.tradePlan().candleCloseTime());
        assertEquals(Instant.parse(baseline.candleCloseTime()).plusSeconds(14_400).toString(), baseline.tradePlan().validUntil());
        service = new CandleOutlookService(client, clock);
        doAnswer(invocation -> {
            Map<String, String> query = invocation.getArgument(1);
            ArrayNode result = page(query);
            if (query.get("after").equals(Long.toString(asOf.toEpochMilli()))) {
                long boundary = boundary(asOf, "4H");
                result.set(98, row(boundary, 99999999, false));
                result.set(99, row(boundary + 14_400_000, 88888888, true));
            }
            return result;
        }).when(client).get(anyString(), anyMap());
        var filtered = service.getOutlook("BTC-USDT-SWAP", "4H", asOf.toString());
        assertEquals(baseline.tradePlan(), filtered.tradePlan());
        assertEquals(baseline.price(), filtered.price()); assertEquals(200, filtered.barCount());
        verify(client, never()).get(eq("/api/v5/market/ticker"), anyMap());
    }

    @Test void fourHourCachedCopyKeepsOriginalPlanAndMissingOrShortWindowSuppressesLevels() {
        seed(NOW, "4H", 200);
        var first = service.getOutlook("BTC-USDT", "4H", null);
        now = NOW.plusSeconds(5);
        var cached = service.getOutlook("BTC-USDT", "4H", null);
        assertSame(first.tradePlan(), cached.tradePlan()); assertEquals(now.toString(), cached.asOf());
        verify(client, times(2)).get(anyString(), anyMap());
        seed(NOW, "4H", 200); rows.remove(80);
        var gap = service.getOutlook("ETH-USDT", "4H", NOW.toString());
        assertEquals("INSUFFICIENT_DATA", gap.status()); assertEquals("UNAVAILABLE", gap.tradePlan().status());
        assertTrue(gap.tradePlan().setups().isEmpty()); assertNull(gap.tradePlan().support());
        seed(NOW, "4H", 60);
        var shortHistory = service.getOutlook("ETH-USDT-SWAP", "4H", NOW.toString());
        assertEquals("UNAVAILABLE", shortHistory.tradePlan().status()); assertNull(shortHistory.tradePlan().atr14());
        assertEquals(shortHistory.price(), shortHistory.tradePlan().referencePrice());
        seed(NOW, "4H", 0);
        var empty = service.getOutlook("BTC-USDT-SWAP", "4H", NOW.toString());
        assertEquals("UNAVAILABLE", empty.tradePlan().status()); assertNull(empty.tradePlan().referencePrice());
        assertNull(empty.tradePlan().candleCloseTime());
    }

    @Test void missingLatestClosedCandleOrInternalGapDisablesBiasInsteadOfUsingAnEarlierOrDisconnectedWindow() {
        rows.remove(0);
        var late = service.getOutlook("BTC-USDT", "15m", NOW.toString());
        assertEquals("INSUFFICIENT_DATA", late.status()); assertEquals("NEUTRAL", late.bias());
        assertNull(late.indicators().ma120()); assertTrue(late.warning().contains("缺失"));
        seed(NOW, "15m", 200); rows.remove(80);
        var gap = service.getOutlook("ETH-USDT", "15m", NOW.toString());
        assertEquals("INSUFFICIENT_DATA", gap.status()); assertNull(gap.indicators().ma50()); assertTrue(gap.warning().contains("缺口"));
    }

    @Test void shortOrEmptyHistoryReportsActualAvailabilityWithoutInventingPricesOrLongAverages() {
        seed(NOW, "15m", 60);
        var shortHistory = service.getOutlook("QQQ-USDT-SWAP", "15m", NOW.toString());
        assertEquals("INSUFFICIENT_DATA", shortHistory.status()); assertEquals(60, shortHistory.barCount());
        assertNotNull(shortHistory.indicators().ma50()); assertNull(shortHistory.indicators().ma120());
        assertTrue(shortHistory.warning().contains("120"));
        seed(NOW, "15m", 0);
        var empty = service.getOutlook("XAUT-USDT", "15m", NOW.toString());
        assertEquals("INSUFFICIENT_DATA", empty.status()); assertNull(empty.price()); assertNull(empty.priceTime());
        assertNull(empty.candleCloseTime()); assertTrue(empty.candles().isEmpty()); assertFalse(empty.summary().contains("最新"));
    }

    @Test void unconfirmedHistoricalCandleCannotBeUsedEvenIfItsCloseTimeHasPassed() {
        rows.get(0).set(8, mapper.getNodeFactory().textNode("0"));
        var value = service.getOutlook("BTC-USDT", "15m", NOW.toString());
        assertEquals("INSUFFICIENT_DATA", value.status()); assertEquals(199, value.barCount());
        assertEquals(Instant.ofEpochMilli(boundary(NOW, "15m") - 900_000).toString(), value.candleCloseTime());
    }

    @Test void invalidNumbersWrongPeriodAlignmentAndConflictingDuplicatesAreRejectedWithoutCaching() {
        rows.get(0).set(4, mapper.getNodeFactory().textNode("NaN")); assertGateway();
        seed(NOW, "15m", 200); rows.get(0).set(0, mapper.getNodeFactory().textNode(Long.toString(boundary(NOW, "15m") - 900_001))); assertGateway();
        seed(NOW, "15m", 200); rows.add(row(Instant.parse(Instant.ofEpochMilli(boundary(NOW, "15m") - 900_000).toString()).toEpochMilli(), 999, true)); assertGateway();
        seed(NOW, "15m", 200); assertEquals("READY", service.getOutlook("BTC-USDT", "15m", NOW.toString()).status());
    }

    @Test void malformedPageOrNonadvancingPaginationCannotProduceApparentlySuccessfulAnalysis() {
        doReturn(mapper.createObjectNode()).when(client).get(anyString(), anyMap()); assertGateway();
        seed(NOW, "15m", 200);
        ArrayNode repeated = page(Map.of("after", Long.toString(NOW.toEpochMilli())));
        doReturn(repeated).when(client).get(anyString(), anyMap()); assertGateway();
    }

    @Test void upstreamFailureDoesNotExposeConnectionDetailsOrRequestALiveTicker() {
        doThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "private upstream details"))
                .when(client).get(anyString(), anyMap());
        assertFalse(assertGateway().getReason().contains("private"));
        verify(client, never()).get(eq("/api/v5/market/ticker"), anyMap());
    }

    @ParameterizedTest @ValueSource(strings = {"2026-10-10", "2026-10-10T06:30:00", "invalid", "", "2026-10-10T06:37:11Z"})
    void missingTimezoneInvalidOrFutureCutoffFailsBeforePublicReads(String asOf) {
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.getOutlook("BTC-USDT", "15m", asOf)).getStatusCode().value());
        verifyNoInteractions(client);
    }

    @Test void invalidBarRemovedAssetsAndPathInjectionFailBeforeReads() {
        for (String instrument : new String[] {"SOL-USDT", "BTC-XRP", "BTC-USDT/../", ""}) {
            assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.getOutlook(instrument, "15m", NOW.toString())).getStatusCode().value());
        }
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.getOutlook("BTC-USDT", "1Dutc", NOW.toString())).getStatusCode().value());
        verifyNoInteractions(client);
    }

    @Test void explicitCutoffsInstrumentsAndPeriodsHaveIndependentCacheEntries() {
        var first = service.getOutlook("BTC-USDT", "15m", NOW.toString());
        now = NOW.plusSeconds(1); assertSame(first, service.getOutlook("BTC-USDT", "15m", NOW.toString()));
        service.getOutlook("BTC-USDT-SWAP", "15m", NOW.toString());
        seed(NOW, "1H", 200); service.getOutlook("BTC-USDT", "1H", NOW.toString());
        seed(NOW.minusSeconds(900), "15m", 200); service.getOutlook("BTC-USDT", "15m", NOW.minusSeconds(900).toString());
        verify(client, times(8)).get(anyString(), anyMap());
    }

    @Test void defaultCurrentWindowSharesCacheAndExpiresAtNextMinuteBoundary() {
        now = Instant.parse("2026-10-10T06:37:50Z"); seed(now, "1m", 200);
        var first = service.getOutlook("BTC-USDT", "1m", null);
        now = now.plusSeconds(5); var cached = service.getOutlook("BTC-USDT", "1m", null);
        assertEquals(first.indicators(), cached.indicators()); assertEquals(now.toString(), cached.asOf());
        assertEquals(first.updatedAt(), cached.updatedAt()); assertTrue(cached.summary().contains("14:37:55"));
        verify(client, times(2)).get(anyString(), anyMap());
        now = Instant.parse("2026-10-10T06:38:00Z"); seed(now, "1m", 200);
        assertEquals(now.toString(), service.getOutlook("BTC-USDT", "1m", null).candleCloseTime());
        verify(client, times(4)).get(anyString(), anyMap());
    }

    @Test void concurrentSameCutoffQueriesShareBoundedHistoryFetchAndCacheHasFiniteCapacity() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new ArrayList<java.util.concurrent.Future<CandleOutlook>>();
            for (int i = 0; i < 8; i++) tasks.add(executor.submit(() -> { gate.await(); return service.getOutlook("BTC-USDT", "15m", NOW.toString()); }));
            gate.countDown(); for (var task : tasks) assertEquals("READY", task.get().status());
        }
        verify(client, times(2)).get(anyString(), anyMap());
        for (int index = 0; index < 130; index++) service.getOutlook("TEST" + index + "-USDT", "15m", NOW.toString());
        service.getOutlook("TEST0-USDT", "15m", NOW.toString());
        verify(client, times(4)).get(anyString(), argThat(query -> "TEST0-USDT".equals(query.get("instId"))));
    }

    private ResponseStatusException assertGateway() {
        var error = assertThrows(ResponseStatusException.class, () -> service.getOutlook("BTC-USDT", "15m", NOW.toString()));
        assertEquals(502, error.getStatusCode().value()); return error;
    }
    private void seed(Instant cutoff, String bar, int count) {
        rows = new ArrayList<>(); long last = boundary(cutoff, bar) - interval(bar);
        for (int index = 0; index < count; index++) rows.add(row(last - index * interval(bar), 100 + count - index, true));
        doAnswer(invocation -> page(invocation.getArgument(1))).when(client).get(anyString(), anyMap());
    }
    private ArrayNode page(Map<String, String> query) {
        long after = Long.parseLong(query.get("after")); ArrayNode result = mapper.createArrayNode();
        rows.stream().filter(row -> Long.parseLong(row.get(0).asText()) < after)
                .sorted(Comparator.comparingLong((ArrayNode row) -> Long.parseLong(row.get(0).asText())).reversed())
                .limit(100).forEach(result::add);
        return result;
    }
    private ArrayNode row(long at, long price, boolean confirmed) {
        return mapper.createArrayNode().add(Long.toString(at)).add(Long.toString(price)).add(Long.toString(price))
                .add(Long.toString(price)).add(Long.toString(price)).add("10").add("10").add("100").add(confirmed ? "1" : "0");
    }
    private static long interval(String bar) {
        return switch (bar) { case "1m" -> 60_000; case "5m" -> 300_000; case "15m" -> 900_000;
            case "1H" -> 3_600_000; case "4H" -> 14_400_000; case "1D" -> 86_400_000;
            case "1W" -> 604_800_000; default -> throw new IllegalArgumentException(); };
    }
    private static long boundary(Instant at, String bar) {
        if ("1W".equals(bar)) {
            long mondayAnchor = Instant.parse("2026-10-04T16:00:00Z").toEpochMilli();
            return mondayAnchor + Math.floorDiv(at.toEpochMilli() - mondayAnchor, interval(bar)) * interval(bar);
        }
        long phase = "1D".equals(bar) ? 28_800_000 : 0;
        return Math.floorDiv(at.toEpochMilli() + phase, interval(bar)) * interval(bar) - phase;
    }
}
