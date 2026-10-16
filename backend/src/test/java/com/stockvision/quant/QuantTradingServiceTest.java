package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockvision.crypto.Candle;
import com.stockvision.crypto.CryptoMarketDataService;
import com.stockvision.crypto.CryptoMarketDataService.CandleHistoryPage;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class QuantTradingServiceTest {
    private static final Instant NOW = Instant.parse("2026-10-10T05:00:30Z");
    private static final long LAST = NOW.toEpochMilli() - 30_000 - 900_000;
    private final ObjectMapper mapper = new ObjectMapper();
    private CryptoMarketDataService market;
    private QuantServiceClient client;
    private QuantTradingService service;

    @BeforeEach void setUp() {
        market = mock(CryptoMarketDataService.class);
        client = mock(QuantServiceClient.class);
        service = new QuantTradingService(market, client, mapper, Clock.fixed(NOW, ZoneOffset.UTC));
        when(client.backtest(any())).thenReturn(mapper.createObjectNode().put("runId", "test-run"));
    }

    @Test void freshDatabaseHistoryDoesNotUsePublicApiAndSendsNumericConfirmedCandles() throws Exception {
        when(market.getHistoryPage("BTC-USDT", "1M", "15m", null, 300, "database"))
                .thenReturn(page(candles(LAST, 300), "database", true));
        JsonNode response = service.backtest(request(300));
        verify(market, times(1)).getHistoryPage(anyString(), anyString(), anyString(), any(), eq(300), anyString());
        ArgumentCaptor<JsonNode> payload = ArgumentCaptor.forClass(JsonNode.class);
        verify(client).backtest(payload.capture());
        assertEquals(300, payload.getValue().path("candles").size());
        assertTrue(payload.getValue().path("candles").get(0).path("volume").isNumber());
        assertTrue(payload.getValue().path("candles").get(0).path("confirmed").booleanValue());
        assertEquals("database", response.path("dataSource").asText());
        assertEquals(300, response.path("actualBars").asInt());
        assertEquals(Instant.ofEpochMilli(LAST).toString(), response.path("dataRange").path("end").asText());
    }

    @Test void paginatesBackwardDeduplicatesSortsAndDropsUnconfirmedOrFutureCandles() throws Exception {
        List<Candle> first = new ArrayList<>(candles(LAST, 299));
        first.add(first.getFirst());
        first.add(candle(LAST + 900_000, false));
        first.add(candle(LAST + 1_800_000, true));
        Collections.reverse(first);
        when(market.getHistoryPage("BTC-USDT", "1M", "15m", null, 300, "database"))
                .thenReturn(page(first, "database", true));
        when(market.getHistoryPage("BTC-USDT", "1M", "15m", null, 300, "auto"))
                .thenReturn(page(first, "api", true));
        long before = LAST - 298 * 900_000L;
        List<Candle> older = new ArrayList<>(candles(before - 900_000L, 300));
        older.add(candle(before, true)); // Defensive duplicate from an upstream adapter.
        when(market.getHistoryPage("BTC-USDT", "1M", "15m", before, 300, "database"))
                .thenReturn(page(older, "database", true));
        JsonNode response = service.backtest(request(300));
        ArgumentCaptor<JsonNode> captured = ArgumentCaptor.forClass(JsonNode.class);
        verify(client).backtest(captured.capture());
        JsonNode rows = captured.getValue().path("candles");
        assertEquals(300, rows.size());
        for (int i = 1; i < rows.size(); i++) {
            long delta = Instant.parse(rows.get(i).path("datetime").asText()).toEpochMilli()
                    - Instant.parse(rows.get(i - 1).path("datetime").asText()).toEpochMilli();
            assertEquals(900_000, delta);
        }
        assertEquals(Instant.ofEpochMilli(LAST).toString(), rows.get(299).path("datetime").asText());
        assertEquals("mixed", response.path("dataSource").asText());
    }

    @Test void fillsCachedGapFromPublicHistoryBeforeRunningEngine() throws Exception {
        List<Candle> broken = new ArrayList<>(candles(LAST, 301));
        broken.remove(100);
        when(market.getHistoryPage("BTC-USDT", "1M", "15m", null, 300, "database"))
                .thenReturn(page(broken, "database", true));
        when(market.getHistoryPage("BTC-USDT", "1M", "15m", null, 300, "auto"))
                .thenReturn(page(candles(LAST, 300), "api", true));
        assertEquals("api", service.backtest(request(300)).path("dataSource").asText());
        verify(client).backtest(any());
    }

    @Test void repairsGapAtPageBoundaryUsingPublicHistory() throws Exception {
        when(market.getHistoryPage("BTC-USDT", "1M", "15m", null, 300, "database"))
                .thenReturn(page(candles(LAST, 300), "database", true));
        long before = LAST - 299 * 900_000L;
        when(market.getHistoryPage("BTC-USDT", "1M", "15m", before, 300, "database"))
                .thenReturn(page(candles(before - 2 * 900_000L, 300), "database", true));
        when(market.getHistoryPage("BTC-USDT", "1M", "15m", before, 300, "auto"))
                .thenReturn(page(candles(before - 900_000L, 300), "api", true));
        JsonNode result = service.backtest(request(301));
        assertEquals(301, result.path("actualBars").asInt());
        assertEquals("mixed", result.path("dataSource").asText());
        verify(market).getHistoryPage("BTC-USDT", "1M", "15m", before, 300, "auto");
    }

    @Test void refusesUnrepairedTimeGapRatherThanFabricatingBars() throws Exception {
        List<Candle> broken = new ArrayList<>(candles(LAST, 301));
        broken.remove(150);
        when(market.getHistoryPage(anyString(), anyString(), anyString(), any(), eq(300), anyString()))
                .thenReturn(page(broken, "api", false));
        var error = assertThrows(ResponseStatusException.class, () -> service.backtest(request(300)));
        assertEquals(422, error.getStatusCode().value());
        assertTrue(error.getReason().contains("时间缺口"));
        verifyNoInteractions(client);
    }

    @Test void insufficientHistoryDoesNotCallEngine() throws Exception {
        when(market.getHistoryPage(anyString(), anyString(), anyString(), any(), eq(300), anyString()))
                .thenReturn(page(candles(LAST, 200), "api", false));
        var error = assertThrows(ResponseStatusException.class, () -> service.backtest(request(300)));
        assertEquals(422, error.getStatusCode().value());
        assertTrue(error.getReason().contains("实际可用 200"));
        verifyNoInteractions(client);
    }

    @Test void oldDatabaseDataRefreshesFirstAndLabelsActualRangeWhenStillStale() throws Exception {
        when(market.getHistoryPage(anyString(), anyString(), anyString(), any(), eq(300), anyString()))
                .thenReturn(page(candles(LAST - 900_000, 300), "database", true));
        JsonNode response = service.backtest(request(300));
        verify(market).getHistoryPage("BTC-USDT", "1M", "15m", null, 300, "auto");
        assertTrue(response.path("dataWarning").asText().contains("回测范围截至"));
    }

    @Test void rejectsUnsupportedCodeAndBasicBoundsBeforeReadingAnyData() throws Exception {
        String[] invalid = {
                "{\"templateId\":\"arbitrary-python\",\"instId\":\"BTC-USDT\"}",
                "{\"templateId\":\"double-ma\",\"instId\":\"BTC-USDT-SWAP\"}",
                "{\"templateId\":\"double-ma\",\"instId\":\"BTC-USDT\",\"bars\":3001}",
                "{\"templateId\":\"double-ma\",\"instId\":\"BTC-USDT\",\"bars\":300.5}",
                "{\"templateId\":\"double-ma\",\"instId\":\"BTC-USDT\",\"capital\":9999}",
                "{\"templateId\":\"double-ma\",\"instId\":\"BTC-USDT\",\"rate\":0.02}",
                "{\"templateId\":\"double-ma\",\"instId\":\"BTC-USDT\",\"slippage\":-1}",
                "{\"templateId\":\"double-ma\",\"instId\":\"BTC-USDT\",\"size\":0}",
                "{\"templateId\":\"double-ma\",\"instId\":\"BTC-USDT\",\"priceTick\":0}",
                "{\"templateId\":\"double-ma\",\"instId\":\"BTC-USDT\",\"parameters\":[]}",
                "{\"templateId\":\"double-ma\",\"instId\":\"BTC-USDT\",\"code\":\"import os\"}",
                "{\"templateId\":\"boll-channel\",\"instId\":\"BTC-USDT\",\"bar\":\"4H\"}",
                "{\"templateId\":\"boll-channel\",\"instId\":\"BTC-USDT\",\"bar\":\"1m\",\"bars\":1799}"
        };
        for (String json : invalid) {
            var error = assertThrows(ResponseStatusException.class, () -> service.backtest(mapper.readTree(json)), json);
            assertEquals(400, error.getStatusCode().value());
        }
        verifyNoInteractions(market, client);
    }

    @Test void translatesMarketFailureAndDoesNotRunBacktest() throws Exception {
        when(market.getHistoryPage(anyString(), anyString(), anyString(), any(), eq(300), anyString()))
                .thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "network unavailable"));
        var error = assertThrows(ResponseStatusException.class, () -> service.backtest(request(300)));
        assertEquals(502, error.getStatusCode().value());
        assertTrue(error.getReason().contains("历史行情暂不可用"));
        verifyNoInteractions(client);
    }

    @Test void rejectsInvalidStrategyParametersBeforeDownloadingHistory() throws Exception {
        String[] parameters = {"{\"fast_window\":20}", "{\"slow_window\":10}",
                "{\"fast_window\":10,\"slow_window\":10}", "{\"fast_window\":2.5}",
                "{\"fast_window\":99}", "{\"python_code\":\"anything\"}",
                "{\"fast_window\":null}", "{\"fast_window\":\"10\"}"};
        for (String parameterJson : parameters) {
            JsonNode input = mapper.readTree("{\"templateId\":\"double-ma\",\"instId\":\"BTC-USDT\",\"parameters\":"
                    + parameterJson + "}");
            assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.backtest(input)).getStatusCode().value());
        }
        String[] invalidBoll = {"{\"boll_dev\":0}", "{\"cci_window\":100}", "{\"atr_window\":2.5}",
                "{\"sl_multiplier\":21}", "{\"fixed_size\":0}", "{\"fast_window\":10}"};
        for (String parameterJson : invalidBoll) {
            JsonNode input = mapper.readTree("{\"templateId\":\"boll-channel\",\"instId\":\"BTC-USDT\",\"parameters\":"
                    + parameterJson + "}");
            assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.backtest(input)).getStatusCode().value());
        }
        verifyNoInteractions(market, client);
    }

    @Test void rejectsInvalidNewTemplateSettingsBeforeAnyHistoricalQuery() throws Exception {
        String[] invalid = {
                "{\"templateId\":\"atr-rsi\",\"parameters\":{\"atr_length\":98,\"atr_ma_length\":3}}",
                "{\"templateId\":\"atr-rsi\",\"parameters\":{\"rsi_entry\":50}}",
                "{\"templateId\":\"dual-thrust\",\"parameters\":{\"k1\":0}}",
                "{\"templateId\":\"dual-thrust\",\"bar\":\"1m\",\"bars\":2999}",
                "{\"templateId\":\"king-keltner\",\"bar\":\"15m\"}",
                "{\"templateId\":\"king-keltner\",\"parameters\":{\"trailing_percent\":51}}",
                "{\"templateId\":\"multi-signal\",\"parameters\":{\"slow_window\":5}}",
                "{\"templateId\":\"multi-signal\",\"parameters\":{\"cci_level\":1001}}",
                "{\"templateId\":\"multi-timeframe\",\"bars\":1799}",
                "{\"templateId\":\"multi-timeframe\",\"parameters\":{\"fast_window\":20}}",
                "{\"templateId\":\"test-strategy\",\"parameters\":{\"test_trigger\":true}}",
                "{\"templateId\":\"test-strategy\",\"parameters\":{\"test_all_done\":false}}",
                "{\"templateId\":\"test-strategy\",\"parameters\":{\"test_trigger\":51}}",
                "{\"templateId\":\"turtle-signal\",\"parameters\":{\"entry_window\":100}}",
                "{\"templateId\":\"turtle-signal\",\"parameters\":{\"fixed_size\":false}}"
        };
        for (String json : invalid) {
            var input = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(json);
            input.put("instId", "BTC-USDT");
            assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.backtest(input), json)
                    .getStatusCode().value());
        }
        verifyNoInteractions(market, client);
    }

    private JsonNode request(int bars) throws Exception {
        return mapper.readTree("{\"templateId\":\"double-ma\",\"instId\":\"BTC-USDT\",\"bars\":" + bars + "}");
    }
    private static CandleHistoryPage page(List<Candle> candles, String source, boolean more) {
        return new CandleHistoryPage(candles, "BTC-USDT", "15m", source,
                "api".equals(source) ? candles.size() : 0, "database".equals(source) ? candles.size() : 0,
                null, more, null);
    }
    private static List<Candle> candles(long newest, int count) {
        var result = new ArrayList<Candle>();
        for (int i = count - 1; i >= 0; i--) result.add(candle(newest - i * 900_000L, true));
        return result;
    }
    private static Candle candle(long time, boolean confirmed) {
        return new Candle(Instant.ofEpochMilli(time).toString(), new BigDecimal("100"), new BigDecimal("101"),
                new BigDecimal("99"), new BigDecimal("100.5"), "1.25", "125", confirmed);
    }
}
