package com.stockvision.crypto;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class CryptoAnalyticsServiceTest {
    private static final String BTC = "BTC-USDT-SWAP", ETH = "ETH-USDT-SWAP";
    private static final Instant NOW = Instant.parse("2026-10-10T15:00:00Z");
    private final ObjectMapper mapper = new ObjectMapper();
    private Instant time;
    private OkxPublicClient client;
    private CryptoTurnoverService turnover;
    private CryptoAnalyticsService service;

    @BeforeEach void setUp() {
        time = NOW;
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return time; }
        };
        client = mock(OkxPublicClient.class); turnover = mock(CryptoTurnoverService.class);
        service = new CryptoAnalyticsService(client, turnover, clock);
    }

    @Test void coinWideRatioUsesRubikFiveMinuteSeriesAndSelectsLatestTimestampRatherThanArrayOrder() {
        when(client.get(anyString(), anyMap())).thenReturn(mapper.createArrayNode()
                .add(ratio(NOW.minusSeconds(600), "1.23"))
                .add(ratio(NOW.minusSeconds(300), "1.42"))
                .add(ratio(NOW.minusSeconds(900), "1.05")));
        var value = service.getLongShortRatio(" btc-usdt-swap ");
        assertEquals(BTC, value.instId()); assertEquals("BTC", value.coinSymbol()); assertEquals("5m", value.period());
        assertEquals(new BigDecimal("1.42"), value.ratio()); assertEquals(NOW.minusSeconds(300).toString(), value.updatedAt());
        verify(client).get("/api/v5/rubik/stat/contracts/long-short-account-ratio", Map.of("ccy", "BTC", "period", "5m"));
        verifyNoInteractions(turnover);
    }
    @Test void longShortRatioIsCachedSixtySecondsSeparatelyPerCoin() {
        when(client.get(anyString(), anyMap())).thenReturn(data(ratio(NOW.minusSeconds(300), "1.42")),
                data(ratio(NOW.minusSeconds(300), "0.72")), data(ratio(NOW, "1.43")));
        var btc = service.getLongShortRatio(BTC); time = NOW.plusSeconds(59);
        assertSame(btc, service.getLongShortRatio(BTC)); assertEquals(new BigDecimal("0.72"), service.getLongShortRatio(ETH).ratio());
        time = NOW.plusSeconds(60); assertEquals(new BigDecimal("1.43"), service.getLongShortRatio(BTC).ratio());
        verify(client, times(3)).get(anyString(), anyMap());
    }
    @Test void staleAndConflictingRatioPointsFailWithoutCacheOrSilentZero() {
        for (JsonNode invalid : List.of(mapper.createArrayNode(), data(ratio(NOW.minusSeconds(1201), "1")),
                data(ratio(NOW.plusSeconds(6), "1")), data(mapper.createArrayNode().add(NOW.toEpochMilli())),
                data(ratio(NOW, "NaN")), data(ratio(NOW, "-1")),
                mapper.createArrayNode().add(ratio(NOW, "1")).add(ratio(NOW, "2")))) {
            when(client.get(anyString(), anyMap())).thenReturn(invalid);
            assertGateway(() -> service.getLongShortRatio(BTC));
        }
        when(client.get(anyString(), anyMap())).thenReturn(data(ratio(NOW, "0")));
        assertEquals(BigDecimal.ZERO, service.getLongShortRatio(BTC).ratio());
    }
    @Test void ratioCacheFreshnessIsRecheckedWithinItsTtl() {
        when(client.get(anyString(), anyMap())).thenReturn(data(ratio(NOW.minusSeconds(1199), "1")), data(ratio(NOW, "2")));
        service.getLongShortRatio(BTC); time = NOW.plusSeconds(2);
        assertEquals(new BigDecimal("2"), service.getLongShortRatio(BTC).ratio()); verify(client, times(2)).get(anyString(), anyMap());
    }
    @Test void basisUsesSignedDifferenceAndPercentageWithRealSpotAndSwapTickerPrices() {
        when(client.get(anyString(), anyMap())).thenReturn(data(ticker("BTC-USDT", "SPOT").put("last", "100.25")),
                data(ticker(BTC, "SWAP").put("last", "99.75")));
        var value = service.getBasis(BTC);
        assertEquals("BTC-USDT", value.spotInstId()); assertEquals(new BigDecimal("100.25"), value.spotPrice());
        assertEquals(new BigDecimal("99.75"), value.swapPrice()); assertEquals(new BigDecimal("-0.50"), value.basis());
        assertEquals(new BigDecimal("-0.4987531172069825"), value.basisPercent());
        verify(client).get("/api/v5/market/ticker", Map.of("instId", "BTC-USDT"));
        verify(client).get("/api/v5/market/ticker", Map.of("instId", BTC)); verifyNoInteractions(turnover);
    }
    @Test void basisTimestampReportsOlderConstituentAndAllowsSkewUpToThirtySeconds() {
        when(client.get(anyString(), anyMap())).thenReturn(data(ticker("ETH-USDT", "SPOT").put("ts", NOW.minusSeconds(30).toEpochMilli())), data(ticker(ETH, "SWAP")));
        assertEquals(NOW.minusSeconds(30).toString(), service.getBasis(ETH).updatedAt());
    }
    @Test void basisRejectsUnsynchronizedPricesAndInvalidProductRows() {
        for (ObjectNode badSpot : List.of(ticker("BTC-USDT", "SPOT").put("ts", NOW.minusSeconds(31).toEpochMilli()),
                ticker("ETH-USDT", "SPOT"), ticker("BTC-USDT", "SWAP"),
                ticker("BTC-USDT", "SPOT").put("last", "0"), ticker("BTC-USDT", "SPOT").putNull("last"))) {
            when(client.get(anyString(), anyMap())).thenReturn(data(badSpot), data(ticker(BTC, "SWAP")));
            assertGateway(() -> service.getBasis(BTC));
        }
        when(client.get(anyString(), anyMap())).thenReturn(data(ticker("BTC-USDT", "SPOT")), data(ticker(ETH, "SWAP")));
        assertGateway(() -> service.getBasis(BTC));
    }
    @Test void orderBookImbalanceWeightsContractQuantitiesWithoutUsingPriceOrOrderCount() {
        ObjectNode row = book();
        row.set("bids", mapper.createArrayNode().add(level("100", "6", "700")).add(level("99", "3", "1")));
        row.set("asks", mapper.createArrayNode().add(level("101", "3", "800")));
        when(client.get(anyString(), anyMap())).thenReturn(data(row));
        var value = service.getOrderBookImbalance(BTC);
        assertEquals(20, value.depth()); assertEquals(new BigDecimal("9"), value.bidSize()); assertEquals(new BigDecimal("3"), value.askSize());
        assertEquals(new BigDecimal("0.5000000000000000"), value.imbalance());
        verify(client).get("/api/v5/market/books", Map.of("instId", BTC, "sz", "20")); verifyNoInteractions(turnover);
    }
    @Test void bookDepthLimitUsesOnlyTopTwentyLevels() {
        ObjectNode row = book(); ArrayNode bids = mapper.createArrayNode();
        for (int i = 0; i < 20; i++) bids.add(level(Integer.toString(100 - i), "0.5", "1"));
        bids.add(level("1", "1000000", "1")); row.set("bids", bids);
        row.set("asks", mapper.createArrayNode().add(level("101", "10", "1")));
        when(client.get(anyString(), anyMap())).thenReturn(data(row));
        var value = service.getOrderBookImbalance(BTC);
        assertEquals(new BigDecimal("10.0"), value.bidSize()); assertEquals(0, value.imbalance().signum());
    }
    @Test void zeroLiquidityProducesUndefinedNullImbalanceAndSingleSidedBookStaysBounded() {
        ObjectNode zero = book(); zero.set("bids", mapper.createArrayNode()); zero.set("asks", mapper.createArrayNode());
        when(client.get(anyString(), anyMap())).thenReturn(data(zero));
        assertNull(service.getOrderBookImbalance(BTC).imbalance());
        ObjectNode oneSide = book(); oneSide.set("asks", mapper.createArrayNode());
        when(client.get(anyString(), anyMap())).thenReturn(data(oneSide));
        assertEquals(0, BigDecimal.ONE.compareTo(service.getOrderBookImbalance(ETH).imbalance()));
    }
    @Test void negativeMalformedPricesSizesAndUnsortedBookAreRejected() {
        List<ArrayNode> badLevels = List.of(mapper.createArrayNode().add(level("100", "-1", "1")),
                mapper.createArrayNode().add(level("0", "1", "1")), mapper.createArrayNode().add(level("NaN", "1", "1")),
                mapper.createArrayNode().add(level("100", "Infinity", "1")), mapper.createArrayNode().add(mapper.createArrayNode().add("100")),
                mapper.createArrayNode().add(level("99", "1", "1")).add(level("100", "1", "1")),
                mapper.createArrayNode().add(level("100", "1", "1")).add(level("100", "2", "1")));
        for (ArrayNode bids : badLevels) {
            ObjectNode row = book(); row.set("bids", bids); when(client.get(anyString(), anyMap())).thenReturn(data(row));
            assertGateway(() -> service.getOrderBookImbalance(BTC));
        }
    }
    @Test void bookProviderHasNoInstrumentFieldButWrongSuppliedInstrumentCannotBeDisplayed() {
        when(client.get(anyString(), anyMap())).thenReturn(data(book().put("instId", ETH)));
        assertGateway(() -> service.getOrderBookImbalance(BTC));
    }
    @Test void swapVolumeAndMinuteTurnoverKeepExactDifferentUnitsAndWindowMetadata() {
        when(client.get(anyString(), anyMap())).thenReturn(data(ticker(BTC, "SWAP")));
        when(turnover.getTurnover(BTC)).thenReturn(turnover("200123.456789", true, false, null));
        var value = service.getVolume(BTC);
        assertEquals(new BigDecimal("1500123.25"), value.contracts24h()); assertEquals(new BigDecimal("15001.2325"), value.coinVolume24h());
        assertEquals(new BigDecimal("200123.456789"), value.turnover24h()); assertEquals("BTC", value.coinSymbol()); assertEquals("USDT", value.quoteCcy());
        assertTrue(value.turnoverComplete()); assertFalse(value.turnoverStale()); assertNull(value.warning());
        assertEquals(NOW.minusSeconds(1439 * 60L).toString(), value.turnoverWindowStart()); assertEquals(NOW.toString(), value.turnoverWindowEnd());
        verify(turnover).getTurnover(BTC);
    }
    @Test void missingTickerVolumesStayNullRatherThanBeingEstimatedFromTurnoverOrPrice() {
        ObjectNode row = ticker(BTC, "SWAP"); row.remove("vol24h"); row.put("volCcy24h", "");
        when(client.get(anyString(), anyMap())).thenReturn(data(row)); when(turnover.getTurnover(BTC)).thenReturn(turnover("200", true, false, null));
        var value = service.getVolume(BTC);
        assertNull(value.contracts24h()); assertNull(value.coinVolume24h()); assertEquals(new BigDecimal("200"), value.turnover24h());
    }
    @Test void incompleteMinuteWindowDoesNotFabricateTurnoverButPreservesTickerVolumes() {
        when(client.get(anyString(), anyMap())).thenReturn(data(ticker(BTC, "SWAP")));
        when(turnover.getTurnover(BTC)).thenReturn(turnover("12", false, false, null));
        var value = service.getVolume(BTC);
        assertNotNull(value.contracts24h()); assertNull(value.turnover24h()); assertFalse(value.turnoverComplete()); assertNotNull(value.warning());
    }
    @Test void turnoverFailuresDoNotTakeAwaySuccessfulTickerMetricsOrLeakUpstreamMessage() {
        when(client.get(anyString(), anyMap())).thenReturn(data(ticker(BTC, "SWAP")));
        when(turnover.getTurnover(BTC)).thenThrow(new IllegalStateException("private database connection details"));
        var value = service.getVolume(BTC);
        assertNotNull(value.contracts24h()); assertNotNull(value.coinVolume24h()); assertNull(value.turnover24h());
        assertFalse(value.turnoverComplete()); assertTrue(value.turnoverStale()); assertFalse(value.warning().contains("private"));
    }
    @Test void storedTurnoverRequiresExplicitStaleFlagWhenMinuteWindowIsOld() {
        when(client.get(anyString(), anyMap())).thenReturn(data(ticker(BTC, "SWAP")));
        when(turnover.getTurnover(BTC)).thenReturn(new CryptoTurnoverService.Turnover(BTC, new BigDecimal("100"), "USDT",
                NOW.minusSeconds(86500).toString(), NOW.minusSeconds(121).toString(), 1440, true, false, null));
        var value = service.getVolume(BTC);
        assertTrue(value.turnoverStale()); assertNotNull(value.warning()); assertEquals(new BigDecimal("100"), value.turnover24h());
    }
    @Test void mismatchedTurnoverIsWithheldWhileTickerRemainsUsable() {
        when(client.get(anyString(), anyMap())).thenReturn(data(ticker(BTC, "SWAP")));
        when(turnover.getTurnover(BTC)).thenReturn(new CryptoTurnoverService.Turnover(ETH, BigDecimal.ONE, "USDT", null, null, 1440, true, false, null));
        var value = service.getVolume(BTC); assertNull(value.turnover24h()); assertTrue(value.turnoverStale()); assertNotNull(value.contracts24h());
    }
    @Test void malformedAndNegativeTickerVolumesAreProviderErrors() {
        for (String field : List.of("vol24h", "volCcy24h")) {
            for (String invalid : List.of("-1", "NaN", "Infinity", "1E10000000")) {
                when(client.get(anyString(), anyMap())).thenReturn(data(ticker(BTC, "SWAP").put(field, invalid)));
                assertGateway(() -> service.getVolume(BTC));
            }
        }
    }
    @Test void realTimeMetricsRequireFreshValidTimestampAndExplicitRows() {
        for (JsonNode invalid : List.of(mapper.createArrayNode(), mapper.createObjectNode(), data(ticker(BTC, "SWAP").putNull("ts")),
                data(ticker(BTC, "SWAP").put("ts", NOW.minusSeconds(121).toEpochMilli())),
                data(ticker(BTC, "SWAP").put("ts", NOW.plusSeconds(6).toEpochMilli())), data(ticker(BTC, "SWAP").put("ts", "1.5")),
                data(ticker(BTC, "SWAP").put("ts", "9223372036854775807")))) {
            when(client.get(anyString(), anyMap())).thenReturn(invalid); assertGateway(() -> service.getVolume(BTC));
        }
    }
    @Test void tenSecondCacheDoesNotHideProviderFailureAfterExpiryOrOlderResponse() {
        when(client.get(anyString(), anyMap())).thenReturn(data(book()), data(book().put("ts", NOW.minusSeconds(1).toEpochMilli())))
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "sensitive upstream error"))
                .thenReturn(data(book().put("ts", NOW.plusSeconds(12).toEpochMilli())));
        var first = service.getOrderBookImbalance(BTC); time = NOW.plusSeconds(9); assertSame(first, service.getOrderBookImbalance(BTC));
        time = NOW.plusSeconds(10); assertTrue(assertGateway(() -> service.getOrderBookImbalance(BTC)).getReason().contains("倒退"));
        time = NOW.plusSeconds(11); assertFalse(assertGateway(() -> service.getOrderBookImbalance(BTC)).getReason().contains("sensitive"));
        time = NOW.plusSeconds(12); assertEquals(time.toString(), service.getOrderBookImbalance(BTC).updatedAt());
        verify(client, times(4)).get(anyString(), anyMap());
    }
    @Test void realTimeCacheNeverServesDataThatBecomesStaleBeforeItsExpiry() {
        when(client.get(anyString(), anyMap())).thenReturn(data(book().put("ts", NOW.minusSeconds(119).toEpochMilli())), data(book().put("ts", NOW.plusSeconds(2).toEpochMilli())));
        service.getOrderBookImbalance(BTC); time = NOW.plusSeconds(2);
        assertEquals(time.toString(), service.getOrderBookImbalance(BTC).updatedAt()); verify(client, times(2)).get(anyString(), anyMap());
    }
    @ParameterizedTest @ValueSource(strings = {"BTC-USDT", "SOL-USDT-SWAP", "BTC-USD-SWAP", "BTC-USDT-SWAP?ccy=ETH", ""})
    void unsupportedProductsFailAllMetricsBeforePublicOrDatabaseRequests(String instrument) {
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.getLongShortRatio(instrument)).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.getBasis(instrument)).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.getOrderBookImbalance(instrument)).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.getVolume(instrument)).getStatusCode().value());
        verifyNoInteractions(client, turnover);
    }
    private ResponseStatusException assertGateway(org.junit.jupiter.api.function.Executable action) {
        var error = assertThrows(ResponseStatusException.class, action); assertEquals(502, error.getStatusCode().value()); return error;
    }
    private ArrayNode ratio(Instant at, String value) { return mapper.createArrayNode().add(Long.toString(at.toEpochMilli())).add(value); }
    private ArrayNode data(JsonNode row) { return mapper.createArrayNode().add(row); }
    private ObjectNode ticker(String instId, String instType) {
        return mapper.createObjectNode().put("instId", instId).put("instType", instType).put("last", "100")
                .put("vol24h", "1500123.25").put("volCcy24h", "15001.2325").put("ts", Long.toString(NOW.toEpochMilli()));
    }
    private ArrayNode level(String price, String size, String orders) { return mapper.createArrayNode().add(price).add(size).add("0").add(orders); }
    private ObjectNode book() {
        ObjectNode row = mapper.createObjectNode().put("ts", Long.toString(NOW.toEpochMilli()));
        row.set("bids", mapper.createArrayNode().add(level("100", "4", "2")));
        row.set("asks", mapper.createArrayNode().add(level("101", "2", "900"))); return row;
    }
    private CryptoTurnoverService.Turnover turnover(String value, boolean complete, boolean stale, String warning) {
        return new CryptoTurnoverService.Turnover(BTC, value == null ? null : new BigDecimal(value), "USDT",
                NOW.minusSeconds(1439 * 60L).toString(), NOW.toString(), 1440, complete, stale, warning);
    }
}
