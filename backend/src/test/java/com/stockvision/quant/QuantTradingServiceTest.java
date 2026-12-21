package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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

    @Test void catalogPublishesRetirementOnlyForTheThreeBtcFourHourSelections() {
        var catalog = mapper.createObjectNode();
        var templates = catalog.putArray("templates");
        for (String id : List.of("zscore-reversion", "adx-regime", "dual-thrust", "double-ma")) {
            templates.addObject().put("id", id).putArray("allowedBars").add("15m").add("4H");
        }
        when(client.templates()).thenReturn(catalog);
        var output = service.templates().path("templates");
        assertEquals(4, output.size());
        for (int index = 0; index < 3; index++) {
            var template = output.get(index);
            assertEquals(2, template.path("allowedBars").size());
            assertEquals(1, template.path("retiredFor").size());
            assertEquals("BTC-USDT-SWAP", template.path("retiredFor").get(0).path("instId").asText());
            assertEquals("4H", template.path("retiredFor").get(0).path("bar").asText());
        }
        assertFalse(output.get(3).has("retiredFor"));
        assertFalse(templates.get(0).has("retiredFor"));
    }

    @Test void freshDatabaseHistoryDoesNotUsePublicApiAndSendsNumericConfirmedCandles() throws Exception {
        when(market.getQuantHistoryPage("BTC-USDT", "15m", null, 300, "database"))
                .thenReturn(page(candles(LAST, 300), "database", true));
        JsonNode response = service.backtest(request(300));
        verify(market, times(1)).getQuantHistoryPage(anyString(), anyString(), any(), eq(300), anyString());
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
        when(market.getQuantHistoryPage("BTC-USDT", "15m", null, 300, "database"))
                .thenReturn(page(first, "database", true));
        when(market.getQuantHistoryPage("BTC-USDT", "15m", null, 300, "auto"))
                .thenReturn(page(first, "api", true));
        long before = LAST - 298 * 900_000L;
        List<Candle> older = new ArrayList<>(candles(before - 900_000L, 300));
        older.add(candle(before, true)); // Defensive duplicate from an upstream adapter.
        when(market.getQuantHistoryPage("BTC-USDT", "15m", before, 300, "database"))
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
        when(market.getQuantHistoryPage("BTC-USDT", "15m", null, 300, "database"))
                .thenReturn(page(broken, "database", true));
        when(market.getQuantHistoryPage("BTC-USDT", "15m", null, 300, "auto"))
                .thenReturn(page(candles(LAST, 300), "api", true));
        assertEquals("api", service.backtest(request(300)).path("dataSource").asText());
        verify(client).backtest(any());
    }

    @Test void eventWindowMatchesExactClosedTimestampsAndFillsDatabaseGaps() {
        long start = LAST - 301 * 900_000L;
        long end = LAST + 900_000L;
        long middle = end - 300 * 900_000L;
        var recent = candles(LAST, 300);
        var gap = new ArrayList<>(recent);
        gap.set(100, candle(Instant.parse(recent.get(100).datetime()).toEpochMilli(), false));
        when(market.getQuantHistoryPage("BTC-USDT", "15m", end, 300, "database"))
                .thenReturn(page(gap, "database", true));
        when(market.getQuantHistoryPage("BTC-USDT", "15m", end, 300, "auto"))
                .thenReturn(page(recent, "api", true));
        when(market.getQuantHistoryPage("BTC-USDT", "15m", middle, 2, "database"))
                .thenReturn(page(candles(middle - 900_000L, 2), "database", true));

        var window = service.confirmedWindow("BTC-USDT", "15m", start, end);
        assertEquals(candles(LAST, 302), window);
        verifyNoInteractions(client);
    }

    @Test void repairsGapAtPageBoundaryUsingPublicHistory() throws Exception {
        when(market.getQuantHistoryPage("BTC-USDT", "15m", null, 300, "database"))
                .thenReturn(page(candles(LAST, 300), "database", true));
        long before = LAST - 299 * 900_000L;
        when(market.getQuantHistoryPage("BTC-USDT", "15m", before, 300, "database"))
                .thenReturn(page(candles(before - 2 * 900_000L, 300), "database", true));
        when(market.getQuantHistoryPage("BTC-USDT", "15m", before, 300, "auto"))
                .thenReturn(page(candles(before - 900_000L, 300), "api", true));
        JsonNode result = service.backtest(request(301));
        assertEquals(301, result.path("actualBars").asInt());
        assertEquals("mixed", result.path("dataSource").asText());
        verify(market).getQuantHistoryPage("BTC-USDT", "15m", before, 300, "auto");
    }

    @Test void refusesUnrepairedTimeGapRatherThanFabricatingBars() throws Exception {
        List<Candle> broken = new ArrayList<>(candles(LAST, 301));
        broken.remove(150);
        when(market.getQuantHistoryPage(anyString(), anyString(), any(), eq(300), anyString()))
                .thenReturn(page(broken, "api", false));
        var error = assertThrows(ResponseStatusException.class, () -> service.backtest(request(300)));
        assertEquals(422, error.getStatusCode().value());
        assertTrue(error.getReason().contains("时间缺口"));
        verifyNoInteractions(client);
    }

    @Test void insufficientHistoryDoesNotCallEngine() throws Exception {
        when(market.getQuantHistoryPage(anyString(), anyString(), any(), eq(300), anyString()))
                .thenReturn(page(candles(LAST, 200), "api", false));
        var error = assertThrows(ResponseStatusException.class, () -> service.backtest(request(300)));
        assertEquals(422, error.getStatusCode().value());
        assertTrue(error.getReason().contains("实际可用 200"));
        verifyNoInteractions(client);
    }

    @Test void oldDatabaseDataRefreshesFirstAndLabelsActualRangeWhenStillStale() throws Exception {
        when(market.getQuantHistoryPage(anyString(), anyString(), any(), eq(300), anyString()))
                .thenReturn(page(candles(LAST - 900_000, 300), "database", true));
        JsonNode response = service.backtest(request(300));
        verify(market).getQuantHistoryPage("BTC-USDT", "15m", null, 300, "auto");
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
                "{\"templateId\":\"boll-channel\",\"instId\":\"BTC-USDT\",\"bar\":\"1H\"}",
                "{\"templateId\":\"boll-channel\",\"instId\":\"BTC-USDT\",\"bar\":\"1m\",\"bars\":1800}"
        };
        for (String json : invalid) {
            var error = assertThrows(ResponseStatusException.class, () -> service.backtest(mapper.readTree(json)), json);
            assertEquals(400, error.getStatusCode().value());
        }
        verifyNoInteractions(market, client);
    }

    @Test void translatesMarketFailureAndDoesNotRunBacktest() throws Exception {
        when(market.getQuantHistoryPage(anyString(), anyString(), any(), eq(300), anyString()))
                .thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "network unavailable"));
        var error = assertThrows(ResponseStatusException.class, () -> service.backtest(request(300)));
        assertEquals(502, error.getStatusCode().value());
        assertTrue(error.getReason().contains("历史行情暂不可用"));
        verifyNoInteractions(client);
    }

    @Test void researchRangeLoadsTheSelectedClosedWindowInsteadOfTheLatestBars() throws Exception {
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        Instant end = start.plusSeconds(14_400L * 299);
        long endExclusive = end.toEpochMilli() + 14_400_000L;
        when(market.getQuantHistoryPage("BTC-USDT", "4H", endExclusive, 300, "database"))
                .thenReturn(page(candles4h(start, 300), "database", false));
        ObjectNode input = mapper.createObjectNode().put("templateId", "double-ma")
                .put("instId", "BTC-USDT").put("bar", "4H").put("bars", 300)
                .put("capital", 200).put("startAt", start.toString()).put("endAt", end.toString());
        var parsed = QuantResearchBacktestRequest.parse(input, mapper);
        var payload = service.prepareResearchBacktest(parsed);
        assertEquals(300, payload.path("candles").size());
        assertEquals(start.toString(), payload.path("dataRange").path("start").asText());
        assertEquals(end.toString(), payload.path("dataRange").path("end").asText());
        verify(market).getQuantHistoryPage("BTC-USDT", "4H", endExclusive, 300, "database");
    }

    @Test void researchRangeRejectsAnEndAfterTheLatestClosedBar() throws Exception {
        Instant start = Instant.parse("2026-09-01T00:00:00Z");
        Instant end = start.plusSeconds(14_400L * 299);
        ObjectNode input = mapper.createObjectNode().put("templateId", "double-ma")
                .put("instId", "BTC-USDT").put("bar", "4H").put("bars", 300)
                .put("capital", 200).put("startAt", start.toString()).put("endAt", end.toString());
        var parsed = QuantResearchBacktestRequest.parse(input, mapper);
        var error = assertThrows(ResponseStatusException.class, () -> service.prepareResearchBacktest(parsed));
        assertEquals(422, error.getStatusCode().value());
        assertTrue(error.getReason().contains("尚未收盘"));
        verifyNoInteractions(client);
    }

    @Test void frozenResearchBacktestUsesTheIsolatedResearchClient() throws Exception {
        ObjectNode frozen = mapper.readTree("""
                {"templateId":"double-ma","instId":"BTC-USDT-SWAP","bar":"4H","dataSource":"database",
                 "actualBars":300,"dataRange":{"start":"2025-01-01T00:00:00Z","end":"2025-01-01T20:00:00Z"},
                 "candles":[]}
                """).deepCopy();
        when(client.researchBacktest(any())).thenReturn(mapper.createObjectNode()
                .put("templateId", "double-ma").put("instId", "BTC-USDT-SWAP").put("bar", "4H"));
        service.executeFrozenBacktest(frozen);
        verify(client).researchBacktest(frozen);
        verify(client, never()).backtest(any());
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
                "{\"templateId\":\"dual-thrust\",\"bar\":\"15m\",\"bars\":399}",
                "{\"templateId\":\"king-keltner\",\"bar\":\"15m\"}",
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
    private static List<Candle> candles4h(Instant start, int count) {
        var result = new ArrayList<Candle>();
        for (int i = 0; i < count; i++) result.add(candle(start.plusSeconds(14_400L * i).toEpochMilli(), true));
        return result;
    }
    private static Candle candle(long time, boolean confirmed) {
        return new Candle(Instant.ofEpochMilli(time).toString(), new BigDecimal("100"), new BigDecimal("101"),
                new BigDecimal("99"), new BigDecimal("100.5"), "1.25", "125", confirmed);
    }
}
