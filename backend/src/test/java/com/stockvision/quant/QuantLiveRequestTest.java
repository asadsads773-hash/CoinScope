package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class QuantLiveRequestTest {
    private final ObjectMapper mapper = new ObjectMapper();
    @Test void removedMinutePeriodCannotStartAnyLiveTemplate() {
        assertThrows(ResponseStatusException.class, () -> QuantLiveRequest.parse(input().put("bar","1m"), mapper));
    }
    @Test void allSixAvailableOfficialTemplatesValidateWithTheirRequiredRealWarmup() {
        for (String template : List.of("double-ma", "boll-channel", "atr-rsi", "dual-thrust", "test-strategy", "turtle-signal")) {
            QuantLiveRequest parsed = QuantLiveRequest.parse(input().put("templateId", template).put("bar", "15m"), mapper);
            assertEquals("BTC-USDT-SWAP", parsed.history().instId());
            assertTrue(parsed.history().bars() >= 300 && parsed.history().bars() <= 3000);
            assertEquals(QuantBacktestRequest.minimumBars(template, "15m"), parsed.history().bars());
        }
    }
    @Test void rejectsSpotMalformedOrRemovedSwapsAndCallerSelectedFundsOrOrderSources() {
        for (String instrument : List.of("BTC-USDT", "SOL-USDT-SWAP", "XRP-USDT-SWAP", "BTC-USD-SWAP", "QQQ-USDT-SWAP?x=1")) {
            assertThrows(ResponseStatusException.class, () -> QuantLiveRequest.parse(input().put("instId", instrument), mapper));
        }
        for (String key : List.of("capital", "rate", "slippage", "candles", "gateway", "apiKey", "bars")) {
            assertThrows(ResponseStatusException.class, () -> QuantLiveRequest.parse(input().put(key, 1), mapper));
        }
    }
    @Test void arbitraryWatchlistSwapsPassIdentifierValidationAndRetainRealContractId() {
        for (String instrument : List.of("XAU-USDT-SWAP", "QQQ-USDT-SWAP", "DOGE-USDT-SWAP", "1INCH-USDT-SWAP")) {
            QuantLiveRequest parsed = QuantLiveRequest.parse(input().put("instId", instrument), mapper);
            assertEquals(instrument, parsed.history().instId());
            assertEquals(300, parsed.history().bars());
        }
    }
    @Test void unitVolumeAndTickMustBeRealPositiveFiniteNumbersWithExchangeSafePrecision() {
        for (String field : List.of("unitVolume", "priceTick")) {
            for (String value : List.of("0", "-1", "0.000000001", "10001")) {
                assertThrows(ResponseStatusException.class, () -> QuantLiveRequest.parse(input().put(field, new BigDecimal(value)), mapper));
            }
            assertThrows(ResponseStatusException.class, () -> QuantLiveRequest.parse(input().put(field, "1"), mapper));
            assertThrows(ResponseStatusException.class, () -> QuantLiveRequest.parse(input().putNull(field), mapper));
        }
    }
    @Test void defaultsOneContractPerStrategyUnitAndRequiresActualTickMetadata() {
        ObjectNode input = input(); input.remove("unitVolume");
        assertEquals(0, BigDecimal.ONE.compareTo(QuantLiveRequest.parse(input, mapper).unitVolume()));
        input.remove("priceTick"); assertThrows(ResponseStatusException.class, () -> QuantLiveRequest.parse(input, mapper));
    }
    @Test void retiredMinuteOnlyStrategiesCannotStartOnAnySupportedPeriod() {
        for (String template : List.of("king-keltner", "multi-signal", "multi-timeframe")) {
            assertEquals(400, assertThrows(ResponseStatusException.class, () ->
                    QuantLiveRequest.parse(input().put("templateId", template), mapper)).getStatusCode().value());
        }
    }
    @Test void wrongStrategyPeriodUnknownParametersAndFastSlowRelationRemainStrict() {
        assertThrows(ResponseStatusException.class, () -> QuantLiveRequest.parse(input().put("templateId", "boll-channel").put("bar", "1H"), mapper));
        ObjectNode unknown = input(); unknown.putObject("parameters").put("code", 1);
        assertThrows(ResponseStatusException.class, () -> QuantLiveRequest.parse(unknown, mapper));
        ObjectNode fast = input(); fast.putObject("parameters").put("fast_window", 20);
        assertThrows(ResponseStatusException.class, () -> QuantLiveRequest.parse(fast, mapper));
    }
    @Test void notionalInputIsExplicitNumericAndExclusiveOfContracts() {
        ObjectNode value = input(); value.remove("unitVolume"); value.put("unitNotionalUsdt", 100);
        assertNull(QuantLiveRequest.parse(value, mapper).unitVolume());
        assertEquals(0, new BigDecimal("100").compareTo(QuantLiveRequest.parse(value, mapper).unitNotionalUsdt()));
        assertThrows(ResponseStatusException.class, () -> QuantLiveRequest.parse(value.deepCopy().put("unitVolume", 1), mapper));
        for (String amount : List.of("0", "-1", "100000001", "0.000000001"))
            assertThrows(ResponseStatusException.class, () -> QuantLiveRequest.parse(value.deepCopy().put("unitNotionalUsdt", new BigDecimal(amount)), mapper));
        assertThrows(ResponseStatusException.class, () -> QuantLiveRequest.parse(value.deepCopy().put("unitNotionalUsdt", "100"), mapper));
    }
    @Test void leverageIsOptionalAndStaysOutsideTheRuntimeParameters() {
        assertNull(QuantLiveRequest.parse(input(), mapper).leverage());
        QuantLiveRequest parsed = QuantLiveRequest.parse(input().put("leverage", new BigDecimal("2.5")), mapper);
        assertEquals(new BigDecimal("2.5"), parsed.leverage());
        assertFalse(parsed.history().payload().has("leverage"));
        assertEquals(0, BigDecimal.valueOf(20).compareTo(QuantLiveRequest.parse(input().put("leverage", 20), mapper).leverage()));
        for (JsonNode value : List.of(mapper.getNodeFactory().numberNode(new BigDecimal("0.5")),
                mapper.getNodeFactory().numberNode(new BigDecimal("20.01")),
                mapper.getNodeFactory().textNode("3"), mapper.getNodeFactory().nullNode())) {
            ObjectNode request = input(); request.set("leverage", value);
            assertThrows(ResponseStatusException.class, () -> QuantLiveRequest.parse(request, mapper));
        }
    }
    private ObjectNode input() { return mapper.createObjectNode().put("templateId", "double-ma").put("instId", "BTC-USDT-SWAP").put("bar", "15m").put("unitVolume", 1).put("priceTick", new BigDecimal("0.1")); }
}
