package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.crypto.Candle;
import com.stockvision.crypto.CryptoMarketDataService;
import com.stockvision.crypto.CryptoMarketDataService.CandleHistoryPage;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.server.ResponseStatusException;

class QuantRobustnessServiceTest {
    private static final String BTC = "BTC-USDT-SWAP";
    private static final Instant NOW = Instant.parse("2026-10-19T04:00:30Z");
    private static final long LAST = NOW.toEpochMilli() - 30_000 - 900_000;
    private final ObjectMapper mapper = new ObjectMapper();
    private QuantTradingService history;
    private OKXDemoGateway gateway;
    private QuantServiceClient runtime;
    private QuantRobustnessService service;

    @BeforeEach void setUp() {
        history = mock(QuantTradingService.class);
        gateway = mock(OKXDemoGateway.class);
        runtime = mock(QuantServiceClient.class);
        when(gateway.instrument(BTC)).thenReturn(instrument());
        when(history.prepareRobustnessHistory(any())).thenAnswer(invocation -> {
            QuantBacktestRequest request = invocation.getArgument(0);
            ObjectNode data = request.payload().deepCopy().put("dataSource", "database").put("actualBars", request.bars());
            data.putObject("dataRange").put("start", "2026-09-01T00:00:00Z").put("end", "2026-10-19T03:45:00Z");
            data.putArray("candles").addObject().put("confirmed", true).put("close", 60000);
            return data;
        });
        when(runtime.robustness(any())).thenReturn(response());
        service = new QuantRobustnessService(history, gateway, runtime, mapper);
    }

    @Test void fixedParametersUseOnlyPublicInstrumentAndKeepContractUnitsAndIdentity() {
        JsonNode result = service.evaluate(request());
        ArgumentCaptor<QuantBacktestRequest> settings = ArgumentCaptor.forClass(QuantBacktestRequest.class);
        verify(history).prepareRobustnessHistory(settings.capture());
        assertEquals(BTC, settings.getValue().instId());
        assertEquals(3000, settings.getValue().bars());
        ArgumentCaptor<JsonNode> captured = ArgumentCaptor.forClass(JsonNode.class);
        verify(runtime).robustness(captured.capture());
        JsonNode payload = captured.getValue();
        assertEquals(BTC, payload.path("instId").asText());
        assertEquals(new BigDecimal("0.01"), payload.path("instrument").path("ctVal").decimalValue());
        assertEquals(new BigDecimal("1"), payload.path("unitVolume").decimalValue());
        assertEquals(new BigDecimal("2"), payload.path("slippageBps").decimalValue());
        assertEquals(new BigDecimal("0.0005"), payload.path("rate").decimalValue());
        assertEquals(new BigDecimal("0.1"), payload.path("priceTick").decimalValue());
        assertEquals("research", result.path("executionMode").asText());
        assertEquals("database", result.path("dataSource").asText());
        assertEquals(3000, result.path("actualBars").asInt());
        assertTrue(result.path("dataRange").isObject());
        verify(gateway).instrument(BTC);
        verifyNoMoreInteractions(gateway, runtime);
    }

    @Test void actualHistoryAdapterLoadsSwapCandlesAndAcceptsStaleClosedRangeWithWarning() {
        CryptoMarketDataService market = mock(CryptoMarketDataService.class);
        var rows = new ArrayList<Candle>();
        long last = LAST - 900_000;
        for (int i = 399; i >= 0; i--) rows.add(new Candle(Instant.ofEpochMilli(last - i * 900_000L).toString(),
                new BigDecimal("60000"), new BigDecimal("61000"), new BigDecimal("59000"), new BigDecimal("60100"), "123", "100", true));
        var page = new CandleHistoryPage(rows.subList(100, 400), BTC, "15m", "api", 300, 0, null, true, "公开历史样本");
        var earlier = new CandleHistoryPage(rows.subList(0, 100), BTC, "15m", "api", 100, 0, null, false, "公开历史样本");
        when(market.getQuantHistoryPage(BTC, "15m", null, 300, "database")).thenReturn(page);
        when(market.getQuantHistoryPage(BTC, "15m", null, 300, "auto")).thenReturn(page);
        when(market.getQuantHistoryPage(BTC, "15m", Instant.parse(rows.get(100).datetime()).toEpochMilli(), 300, "database")).thenReturn(earlier);
        QuantTradingService actualHistory = new QuantTradingService(market, runtime, mapper, Clock.fixed(NOW, ZoneOffset.UTC));
        service = new QuantRobustnessService(actualHistory, gateway, runtime, mapper);
        JsonNode result = service.evaluate(request().put("bars", 400));
        ArgumentCaptor<JsonNode> captured = ArgumentCaptor.forClass(JsonNode.class);
        verify(runtime).robustness(captured.capture());
        JsonNode payload = captured.getValue();
        assertEquals(BTC, payload.path("instId").asText());
        assertEquals(400, payload.path("candles").size());
        assertEquals(new BigDecimal("60100"), payload.path("candles").get(399).path("close").decimalValue());
        assertTrue(payload.path("candles").get(0).path("confirmed").asBoolean());
        assertTrue(payload.path("candles").get(0).path("volume").isNumber());
        assertEquals("api", result.path("dataSource").asText());
        assertTrue(result.path("dataWarning").asText().contains("尚未同步"));
        assertTrue(result.path("dataWarning").asText().contains("公开历史样本"));
        assertEquals(Instant.ofEpochMilli(last).toString(), result.path("dataRange").path("end").asText());
        verify(market, never()).getQuantHistoryPage(eq("BTC-USDT"), anyString(), any(), anyInt(), anyString());
    }

    @Test void invalidInputFailsBeforeAnyHistoryPublicOrRuntimeAccess() {
        String[] invalid = {
                "{\"templateId\":\"unknown\"}", "{\"instId\":\"BTC-USDT\"}",
                "{\"instId\":\"BTC-USDT-SWAP?x=1\"}", "{\"bar\":\"1W\"}",
                "{\"bars\":299}", "{\"bars\":3001}", "{\"bars\":300.5}",
                "{\"bars\":300}", "{\"templateId\":\"test-strategy\"}", "{\"templateId\":\"dual-thrust\",\"bar\":\"1m\"}",
                "{\"capital\":9999}", "{\"unitVolume\":0}", "{\"unitVolume\":101}",
                "{\"unitVolume\":0.000000011}", "{\"rate\":0}", "{\"rate\":0.011}",
                "{\"slippageBps\":0}", "{\"slippageBps\":101}", "{\"slippageBps\":\"2\"}",
                "{\"parameters\":{\"fast_window\":20,\"slow_window\":10}}",
                "{\"parameters\":{\"python_code\":\"x\"}}", "{\"size\":1}", "{\"candles\":[]}"
        };
        for (String json : invalid) {
            ObjectNode input = request();
            try { input.setAll((ObjectNode) mapper.readTree(json)); }
            catch (Exception exception) { throw new AssertionError(exception); }
            assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.evaluate(input), json).getStatusCode().value());
        }
        ObjectNode nan = request(); nan.set("unitVolume", DoubleNode.valueOf(Double.NaN));
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.evaluate(nan)).getStatusCode().value());
        verifyNoInteractions(history, gateway, runtime);
    }

    @Test void mismatchedOrIncompletePublicSpecFailsBeforeHistoryAndRuntime() {
        for (String key : new String[]{"instId", "ctValCcy", "settleCcy", "ctType", "ctVal", "lotSz", "minSz", "tickSz"}) {
            ObjectNode bad = instrument();
            if (SetHolder.NUMERIC.contains(key)) bad.put(key, 0);
            else bad.put(key, "wrong");
            when(gateway.instrument(BTC)).thenReturn(bad);
            assertEquals(502, assertThrows(ResponseStatusException.class, () -> service.evaluate(request()), key).getStatusCode().value());
        }
        ObjectNode inactive = instrument().put("state", "suspend");
        when(gateway.instrument(BTC)).thenReturn(inactive);
        assertEquals(422, assertThrows(ResponseStatusException.class, () -> service.evaluate(request())).getStatusCode().value());
        verifyNoInteractions(history, runtime);
    }

    @Test void unitsMustMeetActualContractLotAndMinimumBeforeHistoryRead() {
        when(gateway.instrument(BTC)).thenReturn(instrument().put("lotSz", new BigDecimal("0.1")).put("minSz", new BigDecimal("0.5")));
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.evaluate(request().put("unitVolume", .4))).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.evaluate(request().put("unitVolume", .55))).getStatusCode().value());
        verifyNoInteractions(history, runtime);
    }

    @Test void mismatchedRuntimeResultsCannotBeShownForSelectedSettings() {
        for (String key : new String[]{"instId", "templateId", "bar"}) {
            when(runtime.robustness(any())).thenReturn(response().put(key, "wrong"));
            assertEquals(502, assertThrows(ResponseStatusException.class, () -> service.evaluate(request()), key).getStatusCode().value());
        }
    }

    @Test void candidateBatchLoadsHistoryOnceAndKeepsConfiguredParameters() {
        ObjectNode input = mapper.createObjectNode().put("instId", BTC).put("bar", "15m").put("bars", 550)
                .put("includeFunding", false).put("breakoutWindow", 14);
        var cases = input.putArray("cases");
        cases.addObject().put("templateId", "double-ma").putObject("parameters").put("fast_window", 12);
        cases.addObject().put("templateId", "ema-cross").putObject("parameters").put("slow_window", 45);
        var result = response();
        var returned = result.putArray("cases");
        for (int index = 0; index < 3; index++) returned.addObject();
        when(runtime.candidates(any())).thenReturn(result);
        assertEquals("database", service.compare(input).path("dataSource").asText());
        verify(history).prepareRobustnessHistory(any());
        var captured = ArgumentCaptor.forClass(JsonNode.class);
        verify(runtime).candidates(captured.capture());
        JsonNode request = captured.getValue();
        assertEquals(14, request.path("breakoutWindow").asInt());
        assertEquals(12, request.path("cases").get(0).path("parameters").path("fast_window").asInt());
        assertEquals(45, request.path("cases").get(1).path("parameters").path("slow_window").asInt());
        assertFalse(request.has("funding"));
        verify(gateway, never()).fundingHistory(anyString(), anyLong(), anyLong());
    }

    @Test void candidateBatchRejectsTheRetiredScopeBeforeReadingHistory() {
        var input = mapper.createObjectNode().put("instId", BTC).put("bar", "4H")
                .put("bars", 600).put("includeFunding", false);
        input.putArray("cases").addObject().put("templateId", "dual-thrust");
        var error = assertThrows(ResponseStatusException.class, () -> service.compare(input));
        assertEquals(422, error.getStatusCode().value());
        assertTrue(error.getReason().contains("下架"));
        verifyNoInteractions(history, gateway, runtime);
    }

    private ObjectNode request() {
        return mapper.createObjectNode().put("templateId", "double-ma").put("instId", BTC).put("bar", "15m");
    }
    private ObjectNode response() {
        return mapper.createObjectNode().put("templateId", "double-ma").put("instId", BTC).put("bar", "15m");
    }
    private ObjectNode instrument() {
        return mapper.createObjectNode().put("instId", BTC).put("ctVal", new BigDecimal("0.01"))
                .put("ctValCcy", "BTC").put("settleCcy", "USDT").put("ctType", "linear").put("state", "live")
                .put("tickSz", new BigDecimal("0.1")).put("lotSz", new BigDecimal("0.01")).put("minSz", new BigDecimal("0.01"));
    }
    private static final class SetHolder {
        private static final java.util.Set<String> NUMERIC = java.util.Set.of("ctVal", "lotSz", "minSz", "tickSz");
    }
}
