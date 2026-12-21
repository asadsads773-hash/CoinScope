package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.crypto.CryptoFundingService;
import com.stockvision.crypto.CryptoOrderFlowService;
import com.stockvision.crypto.FundingRate;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class QuantResearchServiceTest {
    private static final String BTC = "BTC-USDT-SWAP", ETH = "ETH-USDT-SWAP";
    private static final Instant NOW = Instant.parse("2026-10-12T06:00:10Z");
    private final ObjectMapper mapper = new ObjectMapper();
    private Instant time;
    private QuantTradingService history;
    private CryptoOrderFlowService flow;
    private CryptoFundingService funding;
    private QuantServiceClient runtime;
    private QuantResearchService service;

    @BeforeEach void setUp() {
        time = NOW;
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return time; }
        };
        history = mock(QuantTradingService.class); flow = mock(CryptoOrderFlowService.class);
        funding = mock(CryptoFundingService.class); runtime = mock(QuantServiceClient.class);
        when(history.prepareLiveHistory(any())).thenAnswer(invocation -> {
            QuantBacktestRequest request = invocation.getArgument(0);
            return candles(request.intervalMillis(), 0);
        });
        when(flow.getOrderFlow(anyString())).thenAnswer(invocation -> flow(invocation.getArgument(0)));
        when(funding.getRate(anyString())).thenAnswer(invocation -> rate(invocation.getArgument(0), false, NOW));
        when(runtime.research(any())).thenAnswer(invocation -> {
            JsonNode payload = invocation.getArgument(0);
            ObjectNode result = mapper.createObjectNode().put("instId", payload.path("instId").asText())
                    .put("bar", payload.path("bar").asText()).put("updatedAt", NOW.toString());
            result.putObject("regime").put("state", "trend"); result.putObject("risk");
            result.putArray("signals"); result.putArray("research"); result.set("dataChecks", payload.get("dataChecks"));
            return result;
        });
        service = new QuantResearchService(history, flow, funding, runtime, mapper, clock);
    }

    @Test void sendsAlignedClosedHistoryIndependentPublicInputsAndResearchOnlyDiagnostics() {
        JsonNode result = service.research(" btc-usdt-swap ", "15m");
        JsonNode payload = payload();
        assertEquals(BTC, payload.path("instId").asText()); assertEquals(ETH, payload.path("pairedInstId").asText());
        assertEquals(300, payload.path("candles").size()); assertEquals(300, payload.path("pairedCandles").size());
        assertTrue(payload.path("candles").get(0).path("confirmed").asBoolean());
        assertTrue(payload.path("candles").get(0).path("volume").isNumber());
        assertEquals(BTC, payload.path("orderFlow").path("instId").asText());
        assertEquals(BTC, payload.path("funding").path("instId").asText());
        for (String key : new String[] {"candles", "pairedCandles", "orderFlow", "funding"}) assertEquals("ready", status(payload, key));
        assertEquals(NOW.toString(), payload.path("observedAt").asText());
        assertEquals("research", result.path("executionMode").asText()); assertEquals(300, result.path("actualBars").asInt());
        assertEquals("database", result.path("dataSource").asText()); assertTrue(result.path("dataScope").asText().contains("OKX"));
        ArgumentCaptor<QuantBacktestRequest> requests = ArgumentCaptor.forClass(QuantBacktestRequest.class);
        verify(history, times(2)).prepareLiveHistory(requests.capture());
        assertEquals(List.of(BTC, ETH), requests.getAllValues().stream().map(QuantBacktestRequest::instId).toList());
        assertTrue(requests.getAllValues().stream().allMatch(request -> request.bars() == 300));
        verify(runtime, never()).live(anyString(), any()); verify(runtime, never()).backtest(any());
    }

    @ParameterizedTest @ValueSource(strings = {"SOL-USDT-SWAP", "XRP-USDT-SWAP", "BTC-USDT", "QQQ-USD-SWAP", "BTC-USDT-SWAP?bar=1m", ""})
    void unsupportedProductFailsBeforeAllHistoryAndMarketReads(String instrument) {
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.research(instrument, "15m")).getStatusCode().value());
        verifyNoInteractions(history, flow, funding, runtime);
    }

    @ParameterizedTest @ValueSource(strings = {"QQQ-USDT-SWAP", "XAU-USDT-SWAP", "DOGE-USDT-SWAP"})
    void watchlistContractsRetainCandleResearchWithoutPretendingTheyAreBtcEthPairs(String instrument) {
        when(flow.getOrderFlow(instrument)).thenThrow(new ResponseStatusException(HttpStatus.BAD_REQUEST, "unsupported"));
        when(funding.getRate(instrument)).thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "private details"));
        JsonNode result = service.research(instrument, "15m"), payload = payload();
        assertEquals(instrument, result.path("instId").asText());
        assertTrue(result.path("pairedInstId").isNull()); assertTrue(payload.path("pairedCandles").isEmpty());
        assertEquals("unsupported", status(payload, "pairedCandles"));
        assertEquals("unsupported", status(payload, "orderFlow")); assertEquals("unavailable", status(payload, "funding"));
        ArgumentCaptor<QuantBacktestRequest> requests = ArgumentCaptor.forClass(QuantBacktestRequest.class);
        verify(history).prepareLiveHistory(requests.capture()); assertEquals(instrument, requests.getValue().instId());
        verify(runtime, never()).live(anyString(), any()); assertFalse(result.toString().contains("private details"));
    }

    @ParameterizedTest @ValueSource(strings = {"1m", "5m"})
    void unsupportedPeriodFailsBeforeAllReads(String bar) {
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.research(BTC, bar)).getStatusCode().value());
        verifyNoInteractions(history, flow, funding, runtime);
    }

    @Test void selectedHistoryFailureIsFatalWithoutCallingResearchOrOtherMarketFeeds() {
        doThrow(new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "连续已收盘 K 线不足。"))
                .when(history).prepareLiveHistory(any());
        assertEquals(422, assertThrows(ResponseStatusException.class, () -> service.research(BTC, "15m")).getStatusCode().value());
        verifyNoInteractions(flow, funding, runtime);
    }

    @Test void missingPairedFlowAndFundingDataKeepBaseResearchAvailableWithExplicitUnavailableChecks() {
        doThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "private connection details"))
                .when(history).prepareLiveHistory(argThat(request -> request != null && ETH.equals(request.instId())));
        when(flow.getOrderFlow(BTC)).thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "private flow details"));
        when(funding.getRate(BTC)).thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "private funding details"));
        assertEquals("trend", service.research(BTC, "15m").path("regime").path("state").asText());
        JsonNode payload = payload();
        assertTrue(payload.path("pairedCandles").isEmpty()); assertTrue(payload.path("orderFlow").isNull()); assertTrue(payload.path("funding").isNull());
        for (String key : new String[] {"pairedCandles", "orderFlow", "funding"}) assertEquals("unavailable", status(payload, key));
        assertFalse(payload.path("dataChecks").toString().contains("private"));
    }

    @Test void staleFundingIsRetainedOnlyForReadoutAndMarkedStaleForPythonSignalSuppression() {
        when(funding.getRate(BTC)).thenReturn(rate(BTC, false, NOW.minusSeconds(121)));
        service.research(BTC, "15m"); JsonNode payload = payload();
        assertEquals("stale", status(payload, "funding")); assertTrue(payload.path("funding").path("stale").asBoolean());
        assertTrue(payload.path("funding").path("fundingRate").isNumber());
    }

    @Test void mismatchedFlowAndFundingCannotBeUsedForSelectedInstrument() {
        when(flow.getOrderFlow(BTC)).thenReturn(flow(ETH)); when(funding.getRate(BTC)).thenReturn(rate(ETH, false, NOW));
        service.research(BTC, "15m"); JsonNode payload = payload();
        assertTrue(payload.path("orderFlow").isNull()); assertTrue(payload.path("funding").isNull());
        assertEquals("unavailable", status(payload, "orderFlow")); assertEquals("unavailable", status(payload, "funding"));
    }

    @Test void pairedTimestampMismatchDisablesStatisticalArbitrageRatherThanJoiningWrongWindows() {
        ObjectNode paired = candles(900_000L, 0);
        ((ObjectNode) paired.path("candles").get(0)).put("datetime", Instant.parse(paired.path("candles").get(0).path("datetime").asText()).minusSeconds(900).toString());
        doReturn(paired).when(history).prepareLiveHistory(argThat(request -> request != null && ETH.equals(request.instId())));
        service.research(BTC, "15m"); JsonNode payload = payload();
        assertTrue(payload.path("pairedCandles").isEmpty()); assertEquals("unavailable", status(payload, "pairedCandles"));
    }

    @Test void latestClosedBarCannotBeOlderAndBoundaryCrossedDuringInputsMustRetry() {
        doReturn(candles(900_000L, -900_000L)).when(history).prepareLiveHistory(any());
        assertEquals(422, assertThrows(ResponseStatusException.class, () -> service.research(BTC, "15m")).getStatusCode().value());
        verifyNoInteractions(runtime, flow, funding);
        doAnswer(invocation -> candles(900_000L, 0)).when(history).prepareLiveHistory(any());
        when(funding.getRate(BTC)).thenAnswer(invocation -> { time = NOW.plusSeconds(900); return rate(BTC, false, time); });
        assertEquals(422, assertThrows(ResponseStatusException.class, () -> service.research(BTC, "15m")).getStatusCode().value());
        verifyNoInteractions(runtime);
    }

    @Test void historicalFreezeUsesOnlyTheOriginalClosedWindowWithoutLiveFeeds() {
        Instant closedAt = Instant.parse("2026-10-10T04:00:00Z");
        when(history.prepareClosedHistory(any(), eq(closedAt))).thenAnswer(invocation -> {
            QuantBacktestRequest request = invocation.getArgument(0);
            return closedCandles(request.intervalMillis(), closedAt.minusMillis(request.intervalMillis()));
        });

        ObjectNode frozen = service.frozenInput(BTC, "4H", closedAt);

        assertEquals(closedAt.toString(), frozen.path("observedAt").asText());
        assertEquals(300, frozen.path("candles").size());
        assertEquals(closedAt.minusSeconds(4 * 3600).toString(),
                frozen.path("candles").get(299).path("datetime").asText());
        assertEquals(300, frozen.path("pairedCandles").size());
        assertTrue(frozen.path("orderFlow").isNull());
        assertTrue(frozen.path("funding").isNull());
        assertEquals("unavailable", status(frozen, "orderFlow"));
        assertEquals("unavailable", status(frozen, "funding"));
        assertTrue(frozen.path("dataScope").asText().contains("不引用截止时间后"));
        verify(history, times(2)).prepareClosedHistory(any(), eq(closedAt));
        verifyNoInteractions(flow, funding, runtime);
    }

    @Test void historicalFreezeStaysRetryableWhenTheOriginalWindowHasNotArrived() {
        Instant closedAt = Instant.parse("2026-10-10T04:00:00Z");
        doThrow(new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "原收盘时间之前的 K 线尚未同步")).when(history).prepareClosedHistory(any(), eq(closedAt));

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.frozenInput(BTC, "4H", closedAt));

        assertEquals(422, error.getStatusCode().value());
        verifyNoInteractions(flow, funding, runtime);
    }

    @Test void cachedResearchIsCopiedAndExpiresAfterTwentyFiveSeconds() {
        JsonNode first = service.research(BTC, "15m"); ((ObjectNode) first).put("actualBars", -1);
        time = NOW.plusSeconds(24); assertEquals(300, service.research(BTC, "15m").path("actualBars").asInt());
        verify(runtime, times(1)).research(any());
        time = NOW.plusSeconds(25); service.research(BTC, "15m"); verify(runtime, times(2)).research(any());
    }

    @Test void nextCandleBoundaryInvalidatesCacheBeforeNormalTtl() {
        time = Instant.parse("2026-10-12T06:14:50Z");
        service.research(BTC, "15m");
        time = Instant.parse("2026-10-12T06:15:00Z");
        service.research(BTC, "15m"); verify(runtime, times(2)).research(any());
    }

    @Test void fundingFreshnessBoundaryInvalidatesResearchBeforeNormalCacheTtl() {
        when(funding.getRate(BTC)).thenReturn(rate(BTC, false, NOW.minusSeconds(119)));
        service.research(BTC, "15m"); time = NOW.plusSeconds(2);
        service.research(BTC, "15m"); verify(runtime, times(2)).research(any());
    }

    @Test void invalidOrCrossInstrumentRuntimeResponseFailsAndIsNotCached() {
        doReturn(mapper.createObjectNode().put("instId", ETH).put("bar", "15m")).when(runtime).research(any());
        assertEquals(502, assertThrows(ResponseStatusException.class, () -> service.research(BTC, "15m")).getStatusCode().value());
        assertEquals(502, assertThrows(ResponseStatusException.class, () -> service.research(BTC, "15m")).getStatusCode().value());
        verify(runtime, times(2)).research(any());
    }

    private JsonNode payload() {
        ArgumentCaptor<JsonNode> payload = ArgumentCaptor.forClass(JsonNode.class); verify(runtime).research(payload.capture()); return payload.getValue();
    }
    private static String status(JsonNode payload, String key) {
        for (JsonNode check : payload.path("dataChecks")) if (key.equals(check.path("key").asText())) return check.path("status").asText();
        return null;
    }
    private ObjectNode candles(long interval, long offset) {
        long last = Math.floorDiv(time.toEpochMilli(), interval) * interval - interval + offset;
        ObjectNode payload = mapper.createObjectNode().put("dataSource", "database"); ArrayNode rows = payload.putArray("candles");
        for (int i = 299; i >= 0; i--) rows.addObject().put("datetime", Instant.ofEpochMilli(last - i * interval).toString())
                .put("open", 100).put("high", 101).put("low", 99).put("close", 100).put("volume", 1).put("confirmed", true);
        return payload;
    }
    private ObjectNode closedCandles(long interval, Instant last) {
        ObjectNode payload = mapper.createObjectNode().put("dataSource", "database");
        ArrayNode rows = payload.putArray("candles");
        for (int i = 299; i >= 0; i--) {
            rows.addObject().put("datetime", last.minusMillis(i * interval).toString())
                    .put("open", 100).put("high", 101).put("low", 99).put("close", 100)
                    .put("volume", 1).put("confirmed", true);
        }
        return payload;
    }
    private CryptoOrderFlowService.OrderFlow flow(String instrument) {
        String coin = instrument.split("-")[0]; String end = NOW.minusSeconds(10).toString(), start = NOW.minusSeconds(310).toString();
        return new CryptoOrderFlowService.OrderFlow(instrument, coin, "CONTRACTS", "5m", coin, "OKX", "当前合约", end, start, end,
                BigDecimal.TEN, BigDecimal.ONE, new BigDecimal("9"), new BigDecimal("9"),
                List.of(new CryptoOrderFlowService.Point(start, BigDecimal.TEN, BigDecimal.ONE, new BigDecimal("9"), new BigDecimal("9"))), "窗口 CVD");
    }
    private FundingRate rate(String instrument, boolean stale, Instant at) {
        return new FundingRate(instrument, new BigDecimal("0.0002"), null, null, NOW.plusSeconds(3600).toString(),
                NOW.plusSeconds(7200).toString(), at.toString(), stale, stale ? "已保存费率" : null);
    }
}
