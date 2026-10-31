package com.stockvision.crypto;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class FourHourTradePlanCalculatorTest {
    private static final Instant START = Instant.parse("2026-09-01T00:00:00Z");

    @Test void levelsExcludeSignalAndOlderThanTwentyBarsAndAtrUsesWilderSmoothing() {
        List<Candle> candles = history("100", "110", "90", "100", 20);
        candles.add(candle(20, "100", "116", "99", "115", true));
        var plan = calculate(candles);
        assertEquals("READY", plan.status()); assertEquals("LONG", plan.preferredDirection());
        assertNumber("90", plan.support()); assertNumber("110", plan.resistance());
        assertEquals(new BigDecimal("277").divide(new BigDecimal("14"), MathContext.DECIMAL128), plan.atr14());
        assertNumber("115", plan.referencePrice());
        assertEquals(START.plusSeconds(21 * 14_400).toString(), plan.candleCloseTime());
        assertEquals(START.plusSeconds(22 * 14_400).toString(), plan.validUntil());
        assertEquals("CONFIRMED", setup(plan, "RESISTANCE_BREAKOUT_LONG").status());
        // This low occurred before the close-triggered entry; it is not a post-entry stop event.
        assertTrue(candles.getLast().low().compareTo(setup(plan, "RESISTANCE_BREAKOUT_LONG").stopLoss()) < 0);
        assertTrue(plan.reason().contains("并非预测必达"));

        candles.addFirst(candle(-1, "100", "111", "89", "100", true));
        assertNumber("90", calculate(candles).support()); assertNumber("110", calculate(candles).resistance());
    }

    @Test void allFourScenariosRequireTheirOwnClosedCandleTrigger() {
        assertConfirmed("SUPPORT_PULLBACK_LONG", "91", "101", "89", "92", "LONG");
        assertConfirmed("RESISTANCE_PULLBACK_SHORT", "109", "111", "100", "108", "SHORT");
        assertConfirmed("RESISTANCE_BREAKOUT_LONG", "100", "116", "99", "115", "LONG");
        assertConfirmed("SUPPORT_BREAKOUT_SHORT", "100", "101", "84", "85", "SHORT");
        var middle = withSignal("100", "104", "96", "100");
        assertEquals("WAIT", middle.preferredDirection());
        assertTrue(middle.setups().stream().allMatch(value -> "WAITING".equals(value.status())));
        // Merely touching support on a bearish candle is not a bullish recovery.
        assertEquals("WAITING", setup(withSignal("95", "96", "89", "92"), "SUPPORT_PULLBACK_LONG").status());
        // Merely touching resistance on a bullish candle is not a bearish rejection.
        assertEquals("WAITING", setup(withSignal("105", "111", "104", "108"), "RESISTANCE_PULLBACK_SHORT").status());
    }

    @Test void chaseAndCloseBeyondStopBlockOnlyTheCurrentSignal() {
        var rally = withSignal("100", "132", "99", "130");
        var breakout = setup(rally, "RESISTANCE_BREAKOUT_LONG");
        assertEquals("BLOCKED", breakout.status()); assertTrue(breakout.invalidation().contains("超出追价范围"));
        var crash = withSignal("100", "101", "69", "70");
        assertEquals("BLOCKED", setup(crash, "SUPPORT_BREAKOUT_SHORT").status());
        assertEquals("BLOCKED", setup(crash, "SUPPORT_PULLBACK_LONG").status());
        assertEquals("WAIT", crash.preferredDirection());
        assertEquals("CONFIRMED", setup(withSignal("100", "116", "99", "115"), "RESISTANCE_BREAKOUT_LONG").status());
    }

    @Test void everyLegalSetupUsesWorstEntryEdgeForOneRAndTwoRTargets() {
        var plan = withSignal("100", "104", "96", "100");
        assertEquals(4, plan.setups().size());
        for (var value : plan.setups()) {
            boolean isLong = "LONG".equals(value.direction());
            BigDecimal entry = isLong ? value.entryHigh() : value.entryLow();
            BigDecimal risk = isLong ? entry.subtract(value.stopLoss()) : value.stopLoss().subtract(entry);
            assertTrue(risk.signum() > 0);
            assertEquals(0, risk.compareTo(isLong ? value.target1().subtract(entry) : entry.subtract(value.target1())));
            assertEquals(0, risk.multiply(new BigDecimal("2")).compareTo(isLong ? value.target2().subtract(entry) : entry.subtract(value.target2())));
            assertNumber("2", value.rewardRisk());
        }
    }

    @Test void otherPeriodsUnreadyFlatGapsAndUnconfirmedInputsDoNotInventTradeLevels() {
        var candles = history("100", "110", "90", "100", 21);
        assertNull(FourHourTradePlanCalculator.calculate("1H", "READY", true, candles));
        assertUnavailable(FourHourTradePlanCalculator.calculate("4H", "INSUFFICIENT_DATA", true, candles));
        assertUnavailable(FourHourTradePlanCalculator.calculate("4H", "READY", false, candles));
        var unavailable = calculate(history("100", "100", "100", "100", 21));
        assertUnavailable(unavailable); assertNumber("100", unavailable.referencePrice()); assertNotNull(unavailable.candleCloseTime());
        var noPriorRange = history("100", "100", "100", "100", 20);
        noPriorRange.add(candle(20, "100", "116", "99", "115", true));
        assertUnavailable(calculate(noPriorRange));
        assertUnavailable(calculate(null));
        candles.remove(10); assertUnavailable(calculate(candles));
        candles = history("100", "110", "90", "100", 21);
        candles.set(20, candle(20, "100", "110", "90", "100", false)); assertUnavailable(calculate(candles));
        assertNull(calculate(candles).referencePrice());
    }

    @Test void zeroNegativeAndHugeAtrCannotLeakIllegalPricesWhileTinyPricesRemainDistinct() {
        assertUnavailable(calculate(history("0", "0", "0", "0", 21)));
        assertUnavailable(calculate(history("-2", "-1", "-3", "-2", 21)));
        var wide = calculate(history("2", "100", "1", "2", 21));
        assertEquals("READY", wide.status());
        for (var value : wide.setups()) {
            if (value.entryLow() == null) {
                assertEquals("BLOCKED", value.status()); assertNull(value.entryHigh()); assertNull(value.stopLoss());
                assertNull(value.target1()); assertNull(value.target2()); assertNull(value.rewardRisk());
            } else {
                assertTrue(value.entryLow().signum() > 0 && value.stopLoss().signum() > 0 && value.target2().signum() > 0);
            }
        }
        var tiny = calculate(history("0.000000000002", "0.0000000000021", "0.0000000000019", "0.000000000002", 21));
        assertEquals("READY", tiny.status()); assertTrue(tiny.atr14().signum() > 0);
        for (var value : tiny.setups()) {
            assertNotNull(value.entryLow()); assertTrue(value.entryLow().compareTo(value.entryHigh()) < 0);
            assertTrue(value.stopLoss().signum() > 0 && value.target2().signum() > 0);
        }
    }

    private static void assertConfirmed(String id, String open, String high, String low, String close, String direction) {
        var plan = withSignal(open, high, low, close);
        assertEquals("CONFIRMED", setup(plan, id).status()); assertEquals(direction, plan.preferredDirection());
    }
    private static FourHourTradePlan.Setup setup(FourHourTradePlan plan, String id) {
        return plan.setups().stream().filter(value -> id.equals(value.id())).findFirst().orElseThrow();
    }
    private static FourHourTradePlan withSignal(String open, String high, String low, String close) {
        List<Candle> candles = history("100", "110", "90", "100", 20);
        candles.add(candle(20, open, high, low, close, true)); return calculate(candles);
    }
    private static FourHourTradePlan calculate(List<Candle> candles) {
        return FourHourTradePlanCalculator.calculate("4H", "READY", true, candles);
    }
    private static List<Candle> history(String open, String high, String low, String close, int count) {
        List<Candle> candles = new ArrayList<>();
        for (int index = 0; index < count; index++) candles.add(candle(index, open, high, low, close, true));
        return candles;
    }
    private static Candle candle(int index, String open, String high, String low, String close, boolean confirmed) {
        return new Candle(START.plusSeconds(index * 14_400L).toString(), new BigDecimal(open), new BigDecimal(high),
                new BigDecimal(low), new BigDecimal(close), "1", "1", confirmed);
    }
    private static void assertUnavailable(FourHourTradePlan value) {
        assertEquals("UNAVAILABLE", value.status()); assertEquals("WAIT", value.preferredDirection());
        assertNull(value.atr14()); assertNull(value.support()); assertNull(value.resistance()); assertTrue(value.setups().isEmpty());
    }
    private static void assertNumber(String expected, BigDecimal value) { assertEquals(0, new BigDecimal(expected).compareTo(value)); }
}
