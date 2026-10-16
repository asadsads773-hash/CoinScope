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
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class CryptoOrderFlowServiceTest {
    private static final String BTC = "BTC-USDT-SWAP", ETH = "ETH-USDT-SWAP";
    private static final Instant NOW = Instant.parse("2026-10-12T06:00:00Z");
    private final ObjectMapper mapper = new ObjectMapper();
    private Instant time;
    private OkxPublicClient client;
    private Clock clock;
    private CryptoOrderFlowService service;

    @BeforeEach void setUp() {
        time = NOW;
        clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return time; }
        };
        client = mock(OkxPublicClient.class); service = new CryptoOrderFlowService(client, clock);
    }

    @Test void exactContractCoinUnitsAndChronologicalWindowCvdAreIndependentOfProviderOrder() {
        when(client.get(anyString(), anyMap())).thenReturn(rows(
                row(NOW.minusSeconds(300), "9", "3"), row(NOW.minusSeconds(900), "1.25", "10.75"),
                row(NOW.minusSeconds(600), "8.5", "2.5")));
        var flow = service.getOrderFlow(" btc-usdt-swap ");
        assertEquals(BTC, flow.instId()); assertEquals("BTC", flow.coinSymbol()); assertEquals("BTC", flow.unit());
        assertEquals("CONTRACTS", flow.marketType()); assertEquals("5m", flow.period()); assertEquals("OKX", flow.source());
        assertEquals("OKX 当前永续合约", flow.scope());
        assertDecimal("16.25", flow.buyVolume()); assertDecimal("18.75", flow.sellVolume());
        assertDecimal("-2.5", flow.delta()); assertDecimal("-2.5", flow.cvd());
        assertEquals(NOW.minusSeconds(900).toString(), flow.windowStart()); assertEquals(NOW.toString(), flow.windowEnd());
        assertEquals(flow.windowEnd(), flow.updatedAt());
        assertEquals(NOW.minusSeconds(900).toString(), flow.points().getFirst().timestamp());
        assertDecimal("9.5", flow.points().getFirst().cvd()); assertDecimal("3.5", flow.points().get(1).cvd());
        assertDecimal("-2.5", flow.points().getLast().cvd());
        assertTrue(flow.warning().contains("窗口滑动会重置"));
        verify(client).get("/api/v5/rubik/stat/taker-volume-contract", Map.of("instId", BTC, "period", "5m", "unit", "0", "limit", "100"));
    }

    @Test void spotUsesCoinWideScopeAndConvertsGenerationBoundaryToBucketOpening() {
        when(client.get(anyString(), anyMap())).thenReturn(rows(row(NOW, "3", "8"), row(NOW.minusSeconds(300), "6", "2")));
        var flow = service.getOrderFlow("ETH-USDT");
        assertEquals("SPOT", flow.marketType()); assertEquals("ETH", flow.unit());
        assertEquals("OKX ETH 币种全部现货交易对汇总", flow.scope());
        assertEquals(NOW.minusSeconds(600).toString(), flow.windowStart()); assertEquals(NOW.toString(), flow.windowEnd());
        assertEquals(NOW.minusSeconds(300).toString(), flow.points().getLast().timestamp());
        assertDecimal("1", flow.cvd());
        verify(client).get("/api/v5/rubik/stat/taker-volume", Map.of("ccy", "ETH", "instType", "SPOT", "period", "5m"));
    }

    @Test void onlyLatestHundredSpotBucketsParticipateInRollingWindow() {
        ArrayNode data = mapper.createArrayNode();
        for (int i = 0; i < 576; i++) data.add(row(NOW.minusSeconds(300L * i), "1", "2"));
        when(client.get(anyString(), anyMap())).thenReturn(data);
        var flow = service.getOrderFlow("BTC-USDT");
        assertEquals(100, flow.points().size()); assertEquals(NOW.minusSeconds(30000).toString(), flow.windowStart());
        assertDecimal("200", flow.buyVolume()); assertDecimal("100", flow.sellVolume()); assertDecimal("100", flow.cvd());
    }

    @Test void incompleteCurrentContractBucketIsOmittedRatherThanFilledOrAddedToTotals() {
        time = NOW.plusSeconds(60);
        when(client.get(anyString(), anyMap())).thenReturn(rows(row(NOW, "100", "999"), row(NOW.minusSeconds(300), "7", "4")));
        var flow = service.getOrderFlow(BTC);
        assertEquals(1, flow.points().size()); assertEquals(NOW.toString(), flow.windowEnd());
        assertDecimal("4", flow.buyVolume()); assertDecimal("-3", flow.cvd());
    }

    @Test void identicalDuplicatesAreDeduplicatedWithoutDoubleCounting() {
        when(client.get(anyString(), anyMap())).thenReturn(rows(row(NOW.minusSeconds(300), "2", "5"), row(NOW.minusSeconds(300), "2.0", "5.00")));
        var flow = service.getOrderFlow(BTC); assertEquals(1, flow.points().size()); assertDecimal("3", flow.cvd());
    }

    @Test void conflictingDuplicateValuesCannotSilentlyChangeCvd() {
        when(client.get(anyString(), anyMap())).thenReturn(rows(
                row(NOW.minusSeconds(300), "2", "5"), row(NOW.minusSeconds(300), "3", "5")));
        assertGateway(() -> service.getOrderFlow(BTC));
    }

    @Test void gapRecoveredFromSameContractPublicCryptoVolumePreservesTheWholeWindowAndExactCvd() {
        when(client.get(anyString(), anyMap())).thenReturn(rows(
                row(NOW.minusSeconds(900), "1", "3"), row(NOW.minusSeconds(300), "2", "5")),
                rows(row(NOW.minusSeconds(600), "7.25", "4.5")));
        var flow = service.getOrderFlow(ETH);
        assertEquals(3, flow.expectedBuckets()); assertEquals(3, flow.availableBuckets());
        assertTrue(flow.complete()); assertEquals(0, flow.missingBuckets()); assertTrue(flow.warning().contains("补齐"));
        assertEquals(NOW.minusSeconds(900).toString(), flow.windowStart());
        assertDecimal("2.25", flow.cvd()); assertDecimal("12.5", flow.buyVolume()); assertDecimal("10.25", flow.sellVolume());
        assertDecimal("-0.75", flow.points().get(1).cvd());
        verify(client).get("/api/v5/rubik/stat/taker-volume-contract", Map.of("instId", ETH,
                "period", "5m", "unit", "0", "limit", "100", "begin", Long.toString(NOW.minusSeconds(600).toEpochMilli() - 1),
                "end", Long.toString(NOW.minusSeconds(600).toEpochMilli() + 1)));
    }

    @Test void persistentGapReturnsOnlyNewestContinuousActualTailWithZeroResetAndExplicitMissingMetadata() {
        when(client.get(anyString(), anyMap())).thenReturn(rows(
                row(NOW.minusSeconds(1500), "1", "10000"), row(NOW.minusSeconds(1200), "1", "10000"),
                row(NOW.minusSeconds(600), "5", "8"), row(NOW.minusSeconds(300), "10", "4")), mapper.createArrayNode());
        var flow = service.getOrderFlow(ETH);
        assertEquals(5, flow.expectedBuckets()); assertEquals(2, flow.availableBuckets());
        assertFalse(flow.complete()); assertEquals(1, flow.missingBuckets());
        assertEquals(2, flow.points().size()); assertEquals(NOW.minusSeconds(600).toString(), flow.windowStart());
        assertDecimal("3", flow.points().getFirst().cvd()); assertDecimal("-3", flow.cvd());
        assertDecimal("12", flow.buyVolume()); assertDecimal("15", flow.sellVolume());
        assertTrue(flow.warning().contains("不补零")); assertTrue(flow.warning().contains("2 / 5"));
    }

    @Test void repairFailureOrMalformedRepairCannotDestroyValidRecentTailOrLeakConnectionDetails() {
        JsonNode original = rows(row(NOW.minusSeconds(900), "1", "100"), row(NOW.minusSeconds(300), "4", "9"));
        when(client.get(anyString(), anyMap())).thenReturn(original)
                .thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "private connection details"));
        var flow = service.getOrderFlow(BTC);
        assertDecimal("5", flow.cvd()); assertEquals(1, flow.points().size()); assertFalse(flow.warning().contains("private"));
        service = new CryptoOrderFlowService(client, clock);
        doReturn(original, rows(row(NOW.minusSeconds(600), "NaN", "4"))).when(client).get(anyString(), anyMap());
        assertDecimal("5", service.getOrderFlow(BTC).cvd());
    }

    @Test void repairIgnoresUnrequestedBucketsRatherThanMixingAnOutsideWindowOrUnfinishedBucket() {
        when(client.get(anyString(), anyMap())).thenReturn(rows(
                row(NOW.minusSeconds(900), "1", "2"), row(NOW.minusSeconds(300), "1", "4")),
                rows(row(NOW.minusSeconds(1200), "1", "100000"), row(NOW, "1", "100000")));
        var flow = service.getOrderFlow(BTC);
        assertEquals(1, flow.points().size()); assertDecimal("3", flow.cvd()); assertEquals(1, flow.missingBuckets());
    }

    @Test void repairRequestsAreBoundedAcrossMultipleGapsAndPartialCacheRefreshesSooner() {
        ArrayNode original = mapper.createArrayNode();
        for (int i = 1; i <= 12; i++) if (i % 2 == 1 || i == 12) original.add(row(NOW.minusSeconds(300L * i), "1", "2"));
        when(client.get(anyString(), anyMap())).thenAnswer(invocation -> {
            Map<String, String> query = invocation.getArgument(1);
            return query.containsKey("begin") ? mapper.createArrayNode() : original;
        });
        var flow = service.getOrderFlow(BTC); assertFalse(flow.complete());
        verify(client, times(4)).get(anyString(), anyMap());
        time = NOW.plusSeconds(19); assertSame(flow, service.getOrderFlow(BTC));
        time = NOW.plusSeconds(20); service.getOrderFlow(BTC); verify(client, times(8)).get(anyString(), anyMap());
    }

    @Test void spotGapsReturnHonestContinuousTailWithoutRequestingUnrelatedContractVolume() {
        when(client.get(anyString(), anyMap())).thenReturn(rows(
                row(NOW.minusSeconds(600), "1", "1000"), row(NOW, "2", "6")));
        var flow = service.getOrderFlow("ETH-USDT");
        assertEquals("SPOT", flow.marketType()); assertEquals(3, flow.expectedBuckets());
        assertEquals(1, flow.availableBuckets()); assertEquals(1, flow.missingBuckets()); assertFalse(flow.complete());
        assertDecimal("4", flow.cvd()); verify(client, times(1)).get(anyString(), anyMap());
        verify(client, never()).get(eq("/api/v5/rubik/stat/taker-volume-contract"), anyMap());
    }

    @Test void latestWindowRemainsLimitedToHundredTimeBucketsEvenWhenSourceContainsWideMissingSpans() {
        ArrayNode original = mapper.createArrayNode();
        for (int i = 1; i <= 100; i++) original.add(row(NOW.minusSeconds(600L * i - 300), "1", "2"));
        when(client.get(anyString(), anyMap())).thenAnswer(invocation -> {
            Map<String, String> query = invocation.getArgument(1);
            return query.containsKey("begin") ? mapper.createArrayNode() : original;
        });
        var flow = service.getOrderFlow(BTC);
        assertEquals(100, flow.expectedBuckets()); assertEquals(1, flow.availableBuckets()); assertEquals(50, flow.missingBuckets());
        assertEquals(NOW.minusSeconds(300).toString(), flow.windowStart()); assertDecimal("1", flow.cvd());
    }

    @Test void missingMalformedNegativeAndUnboundedValuesNeverBecomeZero() {
        for (JsonNode invalid : List.of(mapper.createArrayNode(), mapper.createObjectNode(),
                rows(mapper.createArrayNode().add(NOW.minusSeconds(300).toEpochMilli()).add("2")),
                rows(row(NOW.minusSeconds(300), "", "5")), rows(row(NOW.minusSeconds(300), "2", "NaN")),
                rows(row(NOW.minusSeconds(300), "Infinity", "5")), rows(row(NOW.minusSeconds(300), "-1", "5")),
                rows(row(NOW.minusSeconds(300), "2", "1E10000000")),
                rows(mapper.createArrayNode().add(NOW.minusSeconds(300).toEpochMilli()).addNull().add("5")))) {
            service = new CryptoOrderFlowService(client, clock);
            when(client.get(anyString(), anyMap())).thenReturn(invalid);
            assertGateway(() -> service.getOrderFlow(BTC));
        }
        service = new CryptoOrderFlowService(client, clock);
        when(client.get(anyString(), anyMap())).thenReturn(rows(row(NOW.minusSeconds(300), "0", "0")));
        assertEquals(BigDecimal.ZERO, service.getOrderFlow(BTC).cvd());
    }

    @Test void staleFutureUnalignedAndInvalidTimestampResponsesFail() {
        for (JsonNode invalid : List.of(rows(row(NOW.minusSeconds(1200), "1", "2")),
                rows(row(NOW.plusSeconds(300), "1", "2")), rows(row(NOW.minusSeconds(301), "1", "2")),
                rows(mapper.createArrayNode().add("1.5").add("1").add("2")),
                rows(mapper.createArrayNode().add("9223372036854775807").add("1").add("2")),
                rows(row(NOW, "1", "2")))) {
            service = new CryptoOrderFlowService(client, clock);
            when(client.get(anyString(), anyMap())).thenReturn(invalid); assertGateway(() -> service.getOrderFlow(BTC));
        }
    }

    @Test void dataRecencyUsesCompletedBucketEndAndIsRecheckedBeforeCacheTtl() {
        when(client.get(anyString(), anyMap())).thenReturn(rows(row(NOW.minusSeconds(900), "1", "2")),
                rows(row(NOW.minusSeconds(300), "1", "3")));
        var flow = service.getOrderFlow(BTC); assertEquals(NOW.minusSeconds(600).toString(), flow.updatedAt());
        time = NOW.plusSeconds(1);
        assertDecimal("2", service.getOrderFlow(BTC).cvd()); verify(client, times(2)).get(anyString(), anyMap());
    }

    @Test void successfulCacheLastsSixtySecondsAndIsSeparateForSpotSwapAndCoins() {
        when(client.get(anyString(), anyMap())).thenReturn(rows(row(NOW.minusSeconds(300), "1", "2")));
        var flow = service.getOrderFlow(BTC); time = NOW.plusSeconds(59);
        assertSame(flow, service.getOrderFlow(BTC)); service.getOrderFlow(ETH); service.getOrderFlow("BTC-USDT");
        verify(client, times(3)).get(anyString(), anyMap());
        time = NOW.plusSeconds(60); service.getOrderFlow(BTC); verify(client, times(4)).get(anyString(), anyMap());
    }

    @Test void failuresHaveThirtySecondCooldownAndNeverReturnOldSuccessOrSensitiveDetails() {
        when(client.get(anyString(), anyMap())).thenReturn(rows(row(NOW.minusSeconds(300), "1", "2")))
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "private connection details"))
                .thenReturn(rows(row(NOW.minusSeconds(300), "1", "4")));
        service.getOrderFlow(BTC); time = NOW.plusSeconds(60);
        assertFalse(assertGateway(() -> service.getOrderFlow(BTC)).getReason().contains("private"));
        time = NOW.plusSeconds(89); assertGateway(() -> service.getOrderFlow(BTC)); verify(client, times(2)).get(anyString(), anyMap());
        time = NOW.plusSeconds(90); assertDecimal("3", service.getOrderFlow(BTC).cvd()); verify(client, times(3)).get(anyString(), anyMap());
    }

    @Test void providerTimestampRollbackIsRejectedAcrossRefreshesAndFailureCooldown() {
        when(client.get(anyString(), anyMap())).thenReturn(rows(row(NOW.minusSeconds(300), "1", "2")),
                rows(row(NOW.minusSeconds(600), "1", "2")), rows(row(NOW.minusSeconds(300), "1", "4")));
        service.getOrderFlow(BTC); time = NOW.plusSeconds(60);
        assertTrue(assertGateway(() -> service.getOrderFlow(BTC)).getReason().contains("倒退"));
        time = NOW.plusSeconds(90); assertDecimal("3", service.getOrderFlow(BTC).cvd());
    }

    @Test void parallelRequestsForOneInstrumentShareOneProviderLoad() {
        when(client.get(anyString(), anyMap())).thenReturn(rows(row(NOW.minusSeconds(300), "1", "2")));
        try (var executor = Executors.newFixedThreadPool(4)) {
            var requests = java.util.stream.IntStream.range(0, 8)
                    .mapToObj(ignored -> CompletableFuture.supplyAsync(() -> service.getOrderFlow(BTC), executor)).toList();
            var first = requests.getFirst().join(); requests.forEach(request -> assertSame(first, request.join()));
        }
        verify(client).get(anyString(), anyMap());
    }

    @ParameterizedTest @ValueSource(strings = {"SOL-USDT", "XRP-USDT-SWAP", "BTC-USD-SWAP", "BTC-USDT-SWAP?ccy=ETH", "QQQ-USDT-SWAP", ""})
    void unsupportedProductsFailBeforeAnyProviderRequests(String instId) {
        var error = assertThrows(ResponseStatusException.class, () -> service.getOrderFlow(instId));
        assertEquals(400, error.getStatusCode().value()); verifyNoInteractions(client);
    }

    private ArrayNode row(Instant at, String sell, String buy) { return mapper.createArrayNode().add(Long.toString(at.toEpochMilli())).add(sell).add(buy); }
    private ArrayNode rows(JsonNode... values) { ArrayNode rows = mapper.createArrayNode(); for (JsonNode value : values) rows.add(value); return rows; }
    private void assertDecimal(String expected, BigDecimal actual) { assertEquals(0, new BigDecimal(expected).compareTo(actual)); }
    private ResponseStatusException assertGateway(org.junit.jupiter.api.function.Executable work) {
        var error = assertThrows(ResponseStatusException.class, work); assertEquals(502, error.getStatusCode().value()); return error;
    }
}
