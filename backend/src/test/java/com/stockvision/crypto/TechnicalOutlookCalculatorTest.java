package com.stockvision.crypto;

import static org.junit.jupiter.api.Assertions.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class TechnicalOutlookCalculatorTest {
    @Test void linearSeriesHasArithmeticAveragesWilderRsiAndStableSeededMacd() {
        var result = TechnicalOutlookCalculator.indicators(series(200, i -> i + 1));
        assertEquals(175.5, result.ma50().doubleValue(), 1e-10);
        assertEquals(140.5, result.ma120().doubleValue(), 1e-10);
        assertEquals(100, result.rsi14().doubleValue(), 1e-10);
        assertEquals(7, result.macdDif().doubleValue(), 1e-10);
        assertEquals(7, result.macdDea().doubleValue(), 1e-10);
        assertEquals(0, result.macdHistogram().doubleValue(), 1e-10);
        assertEquals(190.5, result.bbMiddle().doubleValue(), 1e-10);
        assertEquals(190.5 + 2 * Math.sqrt(33.25), result.bbUpper().doubleValue(), 1e-10);
        assertEquals(190.5 - 2 * Math.sqrt(33.25), result.bbLower().doubleValue(), 1e-10);
    }
    @Test void flatSeriesHasNeutralRsiAndNoArtificialVolatilityOrMomentum() {
        var result = TechnicalOutlookCalculator.indicators(series(200, i -> 100));
        assertEquals(new BigDecimal("5E+1"), result.rsi14());
        assertEquals(0, result.macdHistogram().compareTo(BigDecimal.ZERO));
        assertEquals(0, result.bbUpper().compareTo(result.bbLower()));
        assertEquals("中性震荡", TechnicalOutlookCalculator.interpret(result, BigDecimal.valueOf(100), 200, true).label());
    }
    @Test void fractionalFlatPricesDoNotCreateMomentumFromFloatingPointNoise() {
        var result = TechnicalOutlookCalculator.indicators(series(200, i -> 123.456789));
        assertEquals(0, result.macdDif().signum());
        assertEquals(0, result.macdDea().signum());
        assertEquals(0, result.macdHistogram().signum());
        assertTrue(TechnicalOutlookCalculator.interpret(result, d("123.456789"), 200, true).summary().contains("动能持平"));
    }
    @Test void fewerThan120DaysRetainOnlyAvailableIndicatorsAndNeverInventLongMa() {
        var result = TechnicalOutlookCalculator.indicators(series(60, i -> 100 + i));
        assertNotNull(result.ma50()); assertNull(result.ma120()); assertNotNull(result.rsi14());
        var value = TechnicalOutlookCalculator.interpret(result, BigDecimal.valueOf(160), 60, true);
        assertEquals("INSUFFICIENT_DATA", value.status()); assertEquals("数据不足", value.label());
        assertTrue(value.summary().contains("60")); assertTrue(value.maSummary().contains("120"));
    }
    @Test void mixedMovingAveragesCanHaveBearishShortTermMajorityLikeUsersEthExample() {
        var result = new TechnicalOutlook.Indicators(d("2552.81"), d("2129.25"), d("42.8927"),
                d("2.83966"), d("4"), d("-2.32068"), d("2900"), d("2655.63"), d("2400"));
        var value = TechnicalOutlookCalculator.interpret(result, d("2511.87"), 200, true);
        assertEquals("BEARISH", value.bias()); assertEquals("看跌", value.label());
        assertTrue(value.summary().contains("DIF 低于 DEA"));
        assertTrue(value.maSummary().contains("两条均线之间"));
        assertTrue(value.maSummary().contains("上方均线是阻力参考"));
    }
    @Test void conflictingMomentumRemainsNeutralLikeUsersBtcExample() {
        var result = new TechnicalOutlook.Indicators(d("80834.9"), d("70988.4"), d("52.121"),
                d("100"), d("110"), d("-20"), d("90000"), d("84240.3"), d("79000"));
        var value = TechnicalOutlookCalculator.interpret(result, d("83057.6"), 200, true);
        assertEquals("NEUTRAL", value.bias()); assertEquals("中性震荡", value.label());
        assertTrue(value.maSummary().contains("支撑参考"));
    }
    @Test void unverifiedOrMissingInputsNeverProduceDirectionalAdvice() {
        var result = TechnicalOutlookCalculator.indicators(series(200, i -> 100 + i));
        assertEquals("INSUFFICIENT_DATA", TechnicalOutlookCalculator.interpret(result, BigDecimal.valueOf(300), 200, false).status());
        assertEquals("INSUFFICIENT_DATA", TechnicalOutlookCalculator.interpret(result, null, 200, true).status());
    }
    @Test void smallPriceSummaryAndAveragesNeverRoundPositiveValuesToZero() {
        var result = TechnicalOutlookCalculator.indicators(series(200, i -> .000000012 + i * .0000000001));
        var value = TechnicalOutlookCalculator.interpret(result, d("0.000000032"), 200, true);
        assertTrue(result.ma120().signum() > 0);
        assertTrue(value.summary().contains("价格 0.000000032"));
    }
    private static BigDecimal d(String value) { return new BigDecimal(value); }
    private static List<Candle> series(int count, java.util.function.IntToDoubleFunction close) {
        var values = new ArrayList<Candle>();
        for (int i = 0; i < count; i++) {
            BigDecimal price = BigDecimal.valueOf(close.applyAsDouble(i));
            values.add(new Candle(Instant.parse("2026-01-01T16:00:00Z").plusSeconds(i * 86400L).toString(), price,
                    price, price, price, "10", "100", true));
        }
        return values;
    }
}
