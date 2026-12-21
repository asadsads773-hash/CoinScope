package com.stockvision.crypto;

import static org.junit.jupiter.api.Assertions.*;

import com.stockvision.crypto.PriceBehaviorEvaluator.Evaluation;
import com.stockvision.crypto.PriceBehaviorEvaluator.Outcome;
import com.stockvision.crypto.PriceBehaviorEvaluator.SourceObservation;
import com.stockvision.crypto.WorkbenchStructureCalculator.Analysis;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class PriceBehaviorEvaluatorTest {
    private static final long H4 = WorkbenchStructureCalculator.FOUR_HOURS;
    private static final Instant CLOSED = Instant.ofEpochMilli(61 * H4);

    @Test
    void rebuildUsesOnlyBarsEndingAtOriginalCutoffAndIgnoresAppendedFutureBars() {
        List<Candle> input = neutralRows(61);
        Analysis analysis = WorkbenchStructureCalculator.calculate("BTC-USDT-SWAP", input, CLOSED).analysis();
        SourceObservation observation = observation(analysis, CLOSED, "OPPORTUNITY", "LONG");

        List<Candle> withFuture = new ArrayList<>(input);
        withFuture.add(candle(61, 100, 104, 99, 103, 10));
        withFuture.add(candle(62, 103, 120, 102, 119, 10));

        Evaluation first = PriceBehaviorEvaluator.evaluate(observation, input, 1, "OKX_PUBLIC");
        Evaluation appended = PriceBehaviorEvaluator.evaluate(observation, withFuture, 1, "OKX_PUBLIC");

        assertEquals("MATCHED", first.inputWindow().rebuildStatus());
        assertEquals(analysis.inputDigest(), first.inputWindow().digest());
        assertEquals(first.inputWindow(), appended.inputWindow());
        assertEquals(61, first.inputWindow().bars());
        assertEquals(CLOSED.minusMillis(61 * H4), first.inputWindow().startAt());
        assertEquals(CLOSED, first.inputWindow().endAt());
        assertEquals(first.triggerType(), appended.triggerType());
    }

    @Test
    void unfinishedForwardWindowStaysPending() {
        Analysis analysis = analysis();
        SourceObservation observation = observation(analysis, CLOSED, "OPPORTUNITY", "LONG");
        List<Candle> bars = new ArrayList<>(neutralRows(61));
        bars.add(candle(61, 100, 101, 99, 100, 10));
        bars.add(candle(62, 100, 101, 99, 100, 10));

        Evaluation result = PriceBehaviorEvaluator.evaluate(observation, bars, 6, "OKX_PUBLIC");

        assertEquals(Outcome.PENDING, result.outcome());
        assertEquals(2, result.barsAvailable());
        assertFalse(result.windowComplete());
    }

    @Test
    void missingForwardBarIsDataGapNotInvalidation() {
        Analysis analysis = analysis();
        SourceObservation observation = observation(analysis, CLOSED, "OPPORTUNITY", "LONG");
        List<Candle> bars = new ArrayList<>(neutralRows(61));
        bars.add(candle(61, 100, 101, 99, 100, 10));
        bars.add(candle(62, 100, 101, 99, 100, 10));
        bars.add(candle(64, 100, 101, 99, 100, 10));

        Evaluation result = PriceBehaviorEvaluator.evaluate(observation, bars, 6, "OKX_PUBLIC");

        assertEquals(Outcome.DATA_GAP, result.outcome());
        assertTrue(result.outcomeDetail().contains("缺少"));
        assertEquals(2, result.barsAvailable());
    }

    @Test
    void closeBeyondTargetIsBreakoutAndBeyondInvalidIsInvalidation() {
        Analysis analysis = analysis();
        WorkbenchStructureCalculator.Plan plan = analysis.plans().getFirst();
        SourceObservation observation = observation(analysis, CLOSED, "OPPORTUNITY", "LONG");

        List<Candle> breakout = new ArrayList<>(neutralRows(61));
        breakout.add(candle(61, 100, plan.target() + 1, 99, plan.target() + 0.5, 10));
        Evaluation hit = PriceBehaviorEvaluator.evaluate(observation, breakout, 6, "OKX_PUBLIC");
        assertEquals(Outcome.BREAKOUT, hit.outcome());
        assertNotNull(hit.resolvedAt());
        assertEquals(1, hit.barsToResolution());

        List<Candle> invalidated = new ArrayList<>(neutralRows(61));
        invalidated.add(candle(61, 100, 101, plan.invalid() - 1, plan.invalid() - 0.5, 10));
        Evaluation miss = PriceBehaviorEvaluator.evaluate(observation, invalidated, 6, "OKX_PUBLIC");
        assertEquals(Outcome.INVALIDATED, miss.outcome());
    }

    @Test
    void fallingBackBelowTriggerIsReversalBeforeInvalidation() {
        Analysis analysis = analysis();
        WorkbenchStructureCalculator.Plan plan = analysis.plans().getFirst();
        SourceObservation observation = observation(analysis, CLOSED, "OPPORTUNITY", "LONG");
        List<Candle> bars = new ArrayList<>(neutralRows(61));
        double close = (plan.trigger() + plan.invalid()) / 2;
        bars.add(candle(61, 100, 101, close - 0.1, close, 10));

        Evaluation result = PriceBehaviorEvaluator.evaluate(observation, bars, 6, "OKX_PUBLIC");

        assertEquals(Outcome.REVERSED, result.outcome());
    }

    @Test
    void rebuildMismatchIsNotTreatedAsAValidObservation() {
        Analysis analysis = analysis();
        SourceObservation observation = observation(analysis, CLOSED, "OPPORTUNITY", "LONG",
                "0000000000000000000000000000000000000000000000000000000000000000");

        Evaluation result = PriceBehaviorEvaluator.evaluate(observation, neutralRows(61), 1, "OKX_PUBLIC");

        assertEquals(Outcome.UNVERIFIED, result.outcome());
        assertEquals("MISMATCH", result.inputWindow().rebuildStatus());
        assertFalse(result.triggered());
        assertNull(result.maxFavorableExcursion());
        assertNull(result.forwardReturn());
    }

    @Test
    void missingOriginalWindowIsUnverifiedAndPreservesNoPerformance() {
        Analysis analysis = analysis();
        SourceObservation observation = observation(analysis, CLOSED, "OPPORTUNITY", "LONG");

        Evaluation result = PriceBehaviorEvaluator.evaluate(observation, neutralRows(60), 6, "OKX_PUBLIC");

        assertEquals(Outcome.UNVERIFIED, result.outcome());
        assertEquals("UNAVAILABLE", result.inputWindow().rebuildStatus());
        assertFalse(result.triggered());
        assertNull(result.maxFavorableExcursion());
        assertTrue(result.outcomeDetail().contains("待核验"));
    }

    @Test
    void conflictingForwardBarsAreGapAndNeverProduceNan() {
        Analysis analysis = analysis();
        SourceObservation observation = observation(analysis, CLOSED, "OPPORTUNITY", "LONG");
        List<Candle> bars = new ArrayList<>(neutralRows(61));
        bars.add(candle(61, 100, 101, 99, 100, 10));
        bars.add(candle(61, 100, 102, 98, 101, 10));

        Evaluation result = PriceBehaviorEvaluator.evaluate(observation, bars, 6, "OKX_PUBLIC");

        assertEquals(Outcome.DATA_GAP, result.outcome());
        assertFalse(result.windowComplete());
        assertEquals(0, result.barsAvailable());
        assertNull(result.maxFavorableExcursion());
        assertNull(result.maxAdverseExcursion());
        assertNull(result.forwardReturn());
        assertTrue(result.outcomeDetail().contains("冲突"));
    }

    @Test
    void conflictingDuplicateVolumeIsAlsoTreatedAsGap() {
        Analysis analysis = analysis();
        SourceObservation observation = observation(analysis, CLOSED, "OPPORTUNITY", "LONG");
        List<Candle> bars = new ArrayList<>(neutralRows(61));
        bars.add(candle(61, 100, 101, 99, 100, 10));
        bars.add(candle(61, 100, 101, 99, 100, 11));

        Evaluation result = PriceBehaviorEvaluator.evaluate(observation, bars, 6, "OKX_PUBLIC");

        assertEquals(Outcome.DATA_GAP, result.outcome());
        assertFalse(result.windowComplete());
        assertNull(result.forwardReturn());
    }

    @Test
    void invalidForwardNumericIsGapAndDoesNotCountAsComplete() {
        Analysis analysis = analysis();
        SourceObservation observation = observation(analysis, CLOSED, "OPPORTUNITY", "LONG");
        List<Candle> bars = new ArrayList<>(neutralRows(61));
        bars.add(candle(61, 100, 101, 99, 100, 10));
        bars.add(new Candle(Instant.ofEpochMilli(62 * H4).toString(), decimal(100), decimal(101),
                decimal(99), decimal(0), "10", "100", true));

        Evaluation result = PriceBehaviorEvaluator.evaluate(observation, bars, 6, "OKX_PUBLIC");

        assertEquals(Outcome.DATA_GAP, result.outcome());
        assertEquals(1, result.barsAvailable());
        assertNull(result.maxFavorableExcursion());
        assertFalse(result.windowComplete());
        assertFalse(result.outcomeDetail().contains("NaN"));
    }

    @Test
    void conflictOutsideTheForwardHorizonDoesNotChangeTheResult() {
        Analysis analysis = analysis();
        SourceObservation observation = observation(analysis, CLOSED, "OPPORTUNITY", "LONG");
        List<Candle> bars = new ArrayList<>(neutralRows(61));
        bars.add(candle(61, 100, 101, 99, 100, 10));
        bars.add(candle(62, 100, 101, 99, 100, 10));
        bars.add(candle(62, 100, 102, 98, 101, 10));

        Evaluation result = PriceBehaviorEvaluator.evaluate(observation, bars, 1, "OKX_PUBLIC");

        assertEquals(Outcome.UNRESOLVED, result.outcome());
        assertTrue(result.windowComplete());
    }

    @Test
    void conflictBeforeTheOriginalWindowDoesNotAffectRebuild() {
        Instant cutoff = Instant.ofEpochMilli(62 * H4);
        List<Candle> input = new ArrayList<>();
        for (int index = 1; index < 62; index++) {
            double high = index % 6 == 3 ? 110 : 103;
            double low = index % 6 == 2 ? 90 : 97;
            input.add(candle(index, 100, high, low, 100, 10));
        }
        Analysis analysis = WorkbenchStructureCalculator.calculate("BTC-USDT-SWAP", input, cutoff).analysis();
        SourceObservation observation = observation(analysis, cutoff, "OPPORTUNITY", "LONG");
        List<Candle> withOutsideConflict = new ArrayList<>();
        withOutsideConflict.add(candle(0, 100, 103, 97, 100, 10));
        withOutsideConflict.add(candle(0, 100, 104, 96, 101, 10));
        withOutsideConflict.addAll(input);
        withOutsideConflict.add(candle(62, 100, 101, 99, 100, 10));

        Evaluation result = PriceBehaviorEvaluator.evaluate(observation, withOutsideConflict, 1, "OKX_PUBLIC");

        assertEquals("MATCHED", result.inputWindow().rebuildStatus());
        assertNotEquals(Outcome.UNVERIFIED, result.outcome());
    }

    @Test
    void noSignalObservationIsRecordedButNotTriggered() {
        Analysis analysis = analysis();
        SourceObservation observation = observation(analysis, CLOSED, "NO_SIGNAL", "NONE");

        Evaluation result = PriceBehaviorEvaluator.evaluate(observation, neutralRows(61), 6, "OKX_PUBLIC");

        assertEquals(Outcome.NO_SIGNAL, result.outcome());
        assertFalse(result.triggered());
        assertEquals("NONE", result.direction());
    }

    private static Analysis analysis() {
        return WorkbenchStructureCalculator.calculate("BTC-USDT-SWAP", neutralRows(61), CLOSED).analysis();
    }

    private static SourceObservation observation(Analysis analysis, Instant cutoff, String status, String direction) {
        return observation(analysis, cutoff, status, direction, analysis.inputDigest());
    }

    private static SourceObservation observation(Analysis analysis, Instant cutoff, String status, String direction,
            String digest) {
        return new SourceObservation(7, "BTC-USDT-SWAP", "4H", cutoff, cutoff.plusSeconds(60),
                WorkbenchStructureCalculator.VERSION, "OKX_PUBLIC", digest, status, direction,
                "OPPORTUNITY".equals(status) ? null : "收盘价未确认支撑反弹或阻力回落条件。", "{}",
                zone(analysis.support()), zone(analysis.resistance()), zone(analysis.baseSupport()),
                zone(analysis.baseResistance()), plan(analysis.plans().get(0)), plan(analysis.plans().get(1)),
                analysis.signalOpenAt());
    }

    private static PriceBehaviorEvaluator.Zone zone(WorkbenchStructureCalculator.Zone zone) {
        return new PriceBehaviorEvaluator.Zone(zone.center(), zone.lower(), zone.upper(), zone.count());
    }

    private static PriceBehaviorEvaluator.Plan plan(WorkbenchStructureCalculator.Plan plan) {
        return new PriceBehaviorEvaluator.Plan(plan.direction(), plan.trigger(), plan.invalid(),
                plan.target(), true);
    }

    private static List<Candle> neutralRows(int count) {
        List<Candle> rows = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            double high = index % 6 == 3 ? 110 : 103;
            double low = index % 6 == 2 ? 90 : 97;
            rows.add(candle(index, 100, high, low, 100, 10));
        }
        return rows;
    }

    private static Candle candle(int index, double open, double high, double low, double close, double volume) {
        return new Candle(Instant.ofEpochMilli(index * H4).toString(), decimal(open), decimal(high),
                decimal(low), decimal(close), decimal(volume).toPlainString(),
                decimal(volume * 10).toPlainString(), true);
    }

    private static BigDecimal decimal(double value) {
        return BigDecimal.valueOf(value);
    }
}
