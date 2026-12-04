package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class QuantBacktestRequestTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test void watchlistSpotIdentifiersAreAcceptedWhileContractMalformedAndRemovedIdsAreRejected() {
        for (String symbol : java.util.List.of("DOGE-USDT", "1INCH-USDT", "XAUT-USDT"))
            assertEquals(symbol, QuantBacktestRequest.parse(base("double-ma").put("instId", symbol), mapper).instId());
        for (String symbol : java.util.List.of("SOL-USDT", "XRP-USDT", "QQQ-USDT-SWAP", "BTC-USDT?x=1", "btc-usdt", "BTC-USD"))
            assertThrows(ResponseStatusException.class, () -> QuantBacktestRequest.parse(base("double-ma").put("instId", symbol), mapper));
    }

    @ParameterizedTest
    @CsvSource({
            "double-ma,15m,1000,fast_window,10",
            "boll-channel,15m,1000,boll_dev,3.4",
            "atr-rsi,15m,1000,atr_length,22",
            "dual-thrust,15m,1000,k1,0.4",
            "test-strategy,15m,1000,test_trigger,10",
            "turtle-signal,15m,1000,entry_window,20"
    })
    void acceptsEveryAvailableOfficialTemplateWithItsOriginalDefaultAndUsablePeriod(String template,
            String expectedBar, int expectedBars, String parameter, String value) {
        QuantBacktestRequest request = QuantBacktestRequest.parse(base(template), mapper);
        assertEquals(expectedBar, request.bar());
        assertEquals(expectedBars, request.bars());
        assertEquals(0, request.payload().path("parameters").path(parameter).decimalValue()
                .compareTo(new java.math.BigDecimal(value)));
    }

    @ParameterizedTest
    @CsvSource({"boll-channel,15m,300", "boll-channel,4H,300", "ema-cross,4H,300",
            "dual-thrust,15m,400", "dual-thrust,1H,300", "dual-thrust,4H,300"})
    void rejectsOneBarLessThanRequiredWarmupAndAcceptsExactMinimum(String template, String bar, int minimum) {
        ObjectNode input = base(template).put("bar", bar).put("bars", minimum - 1);
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> QuantBacktestRequest.parse(input, mapper)).getStatusCode().value());
        input.put("bars", minimum);
        assertEquals(minimum, QuantBacktestRequest.parse(input, mapper).bars());
    }

    @ParameterizedTest
    @ValueSource(strings = {"double-ma", "boll-channel", "dual-thrust", "adx-regime"})
    void rejectsRemovedMinutePeriodWithoutFallback(String template) {
        ObjectNode input = base(template).put("bar", "1m").put("bars", 3000);
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> QuantBacktestRequest.parse(input, mapper)).getStatusCode().value());
    }

    @ParameterizedTest
    @ValueSource(strings = {"king-keltner", "multi-signal", "multi-timeframe"})
    void rejectsRetiredTemplatesEvenWithAnAvailablePeriod(String template) {
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> QuantBacktestRequest.parse(base(template).put("bar", "15m"), mapper)).getStatusCode().value());
    }

    @Test void atrRsiCombinedLookbackCannotExceedUpstreamArrayCapacity() {
        ObjectNode input = base("atr-rsi");
        input.putObject("parameters").put("atr_length", 98).put("atr_ma_length", 3);
        assertTrue(assertThrows(ResponseStatusException.class, () -> QuantBacktestRequest.parse(input, mapper))
                .getReason().contains("不能超过 100"));
        input.withObject("parameters").put("atr_ma_length", 2);
        assertEquals(98, QuantBacktestRequest.parse(input, mapper).payload().path("parameters").path("atr_length").asInt());
    }

    @Test void validatesFastAndSlowWindowsIncludingOmittedOriginalDefaults() {
        ObjectNode input = base("double-ma");
        input.putObject("parameters").put("fast_window", 20);
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> QuantBacktestRequest.parse(input, mapper)).getStatusCode().value());
        input.withObject("parameters").put("fast_window", 2).put("slow_window", 3);
        assertEquals(2, QuantBacktestRequest.parse(input, mapper).payload().path("parameters").path("fast_window").asInt());
    }

    @Test void acceptsEma20And100WithoutExpandingOriginalSmaRange() {
        ObjectNode input = base("ema-cross").put("bar", "4H");
        input.putObject("parameters").put("fast_window", 20).put("slow_window", 100);
        var parsed = QuantBacktestRequest.parse(input, mapper);
        assertEquals(100, parsed.payload().path("parameters").path("slow_window").asInt());
        assertEquals(200, QuantBacktestRequest.warmupBars(parsed.templateId(), parsed.bar()));
        input.put("templateId", "double-ma");
        assertThrows(ResponseStatusException.class, () -> QuantBacktestRequest.parse(input, mapper));
    }

    @Test void testStrategyOnlyAllowsIntegerTriggerAndRejectsRuntimeBooleanVariable() {
        ObjectNode input = base("test-strategy");
        input.putObject("parameters").put("test_trigger", true);
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> QuantBacktestRequest.parse(input, mapper)).getStatusCode().value());
        input.putObject("parameters").put("test_all_done", false);
        assertTrue(assertThrows(ResponseStatusException.class, () -> QuantBacktestRequest.parse(input, mapper))
                .getReason().contains("未知字段"));
        input.putObject("parameters").put("test_trigger", 50);
        assertEquals(1, QuantBacktestRequest.parse(input, mapper).payload().path("parameters").size());
    }

    @Test void turtleUnitSizeIsIntegralToPreserveFourLayerComparisons() {
        ObjectNode input = base("turtle-signal");
        input.putObject("parameters").put("fixed_size", 0.7);
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> QuantBacktestRequest.parse(input, mapper)).getStatusCode().value());
        input.withObject("parameters").put("fixed_size", 2);
        assertEquals(2, QuantBacktestRequest.parse(input, mapper).payload().path("parameters").path("fixed_size").asInt());
    }

    @ParameterizedTest
    @ValueSource(strings = {"adx-regime", "tsmom", "zscore-reversion", "supertrend", "squeeze"})
    void customStrategiesHaveAlignedDefaultsForAllAvailablePeriods(String template) {
        for (String bar : new String[] {"15m", "1H", "4H"}) {
            var request = QuantBacktestRequest.parse(base(template).put("bar", bar).put("bars", 300), mapper);
            var parameters = request.payload().path("parameters");
            assertEquals(300, QuantBacktestRequest.minimumBars(template, bar));
            assertEquals(1, parameters.path("fixed_size").asInt());
            assertEquals(20, parameters.path("target_volatility").asInt());
            assertEquals(20, parameters.path("volatility_window").asInt());
            assertEquals(1, parameters.path("max_position").asInt());
            assertTrue(parameters.size() <= 16);
        }
    }

    @Test void newCrossFieldThresholdsAreCheckedAgainstOmittedDefaults() {
        ObjectNode adx = base("adx-regime");
        adx.putObject("parameters").put("adx_lower", 25);
        assertThrows(ResponseStatusException.class, () -> QuantBacktestRequest.parse(adx, mapper));
        adx.withObject("parameters").put("adx_lower", 19).put("adx_upper", 21);
        assertEquals(21, QuantBacktestRequest.parse(adx, mapper).payload().path("parameters").path("adx_upper").asInt());
        for (String template : new String[] {"adx-regime", "zscore-reversion"}) {
            ObjectNode zscore = base(template);
            zscore.putObject("parameters").put("exit_z", 2);
            assertThrows(ResponseStatusException.class, () -> QuantBacktestRequest.parse(zscore, mapper));
            zscore.withObject("parameters").put("exit_z", 0.25).put("entry_z", 1.75);
            assertEquals(0.25, QuantBacktestRequest.parse(zscore, mapper).payload().path("parameters").path("exit_z").asDouble());
        }
    }

    @Test void volatilitySizingAllowsFractionalUnitsAndZeroToDisableTargetButRejectsUnknownAndOutOfBoundsFields() {
        ObjectNode input = base("tsmom");
        input.putObject("parameters").put("fixed_size", 0.015).put("max_position", 0.015).put("target_volatility", 0);
        assertEquals(0.015, QuantBacktestRequest.parse(input, mapper).payload().path("parameters").path("fixed_size").asDouble());
        for (String invalid : new String[] {"{\"target_volatility\":-1}", "{\"target_volatility\":201}",
                "{\"volatility_window\":2.5}", "{\"volatility_window\":101}", "{\"momentum_window\":1}",
                "{\"momentum_threshold\":21}", "{\"max_position\":0}", "{\"python_code\":1}"}) {
            try { input.set("parameters", mapper.readTree(invalid)); }
            catch (Exception exception) { throw new AssertionError(exception); }
            assertEquals(400, assertThrows(ResponseStatusException.class, () -> QuantBacktestRequest.parse(input, mapper)).getStatusCode().value());
        }
    }

    @ParameterizedTest @ValueSource(strings = {"order-flow", "funding", "stat-arb"})
    void researchOnlyModelsCannotBeBacktestedOrStartedAsCtaTemplates(String template) {
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> QuantBacktestRequest.parse(base(template), mapper)).getStatusCode().value());
    }

    private ObjectNode base(String template) {
        return mapper.createObjectNode().put("templateId", template).put("instId", "BTC-USDT");
    }
}
