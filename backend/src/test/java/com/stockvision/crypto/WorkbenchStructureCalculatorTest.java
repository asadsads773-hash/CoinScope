package com.stockvision.crypto;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

class WorkbenchStructureCalculatorTest {
    private static final long H4 = WorkbenchStructureCalculator.FOUR_HOURS;
    private static final Instant CLOSED_AT = Instant.ofEpochMilli(61 * H4);
    private static final Instant NEXT_CLOSED_AT = Instant.ofEpochMilli(62 * H4);
    private static final String INST = "BTC-USDT-SWAP";

    @Test
    void matchesZoneFixtureAndIgnoresFutureBars() {
        List<Candle> rows = series();
        var result = WorkbenchStructureCalculator.calculate(INST, rows, CLOSED_AT);

        assertNotNull(result.analysis());
        assertNull(result.rejectionReason());
        var analysis = result.analysis();
        assertEquals(90.0, analysis.support().center());
        assertEquals(10, analysis.support().count());
        assertEquals(110.0, analysis.resistance().center());
        assertEquals(10, analysis.resistance().count());
        assertEquals(8.321519878309806, analysis.atr(), 1e-12);
        assertEquals(88.54373402129579, analysis.support().lower(), 1e-12);
        assertEquals(91.45626597870421, analysis.support().upper(), 1e-12);
        assertEquals(108.54373402129579, analysis.resistance().lower(), 1e-12);
        assertEquals(0, analysis.zoneSide());

        List<Candle> changed = new ArrayList<>(rows);
        changed.set(61, candle(61, 100, 900, 80, 800, 999));
        changed.add(candle(62, 100, 1000, 1, 999, 1000));
        var replayed = WorkbenchStructureCalculator.calculate(INST, changed, CLOSED_AT).analysis();
        assertEquals(analysis, replayed);
        assertEquals(analysis.inputDigest(), replayed.inputDigest());
    }

    @Test
    void confirmedSupportRecoveryProducesLongPlanWithVersionedBounds() {
        var neutral = WorkbenchStructureCalculator.calculate(INST, series(), CLOSED_AT).analysis();
        double close = neutral.support().upper() + 0.5;
        List<Candle> rows = new ArrayList<>(series());
        rows.set(60, candle(60, close - 0.25, close + 0.25, neutral.support().upper() - 0.1, close, 20));

        var result = WorkbenchStructureCalculator.calculate(INST, rows, CLOSED_AT);

        assertNotNull(result.analysis());
        var analysis = result.analysis();
        assertEquals(1, analysis.zoneSide());
        var longPlan = analysis.plans().stream().filter(plan -> "LONG".equals(plan.direction())).findFirst().orElseThrow();
        var shortPlan = analysis.plans().stream().filter(plan -> "SHORT".equals(plan.direction())).findFirst().orElseThrow();
        assertTrue(longPlan.confirmed());
        assertFalse(shortPlan.confirmed());
        assertEquals(neutral.support().upper(), longPlan.trigger(), 1e-12);
        assertEquals(neutral.support().lower(), longPlan.invalid(), 1e-12);
        assertEquals(neutral.resistance().lower(), longPlan.target(), 1e-12);
        assertEquals(64, analysis.inputDigest().length());
        assertEquals(analysis.dataCutoffAt(), CLOSED_AT);
        assertEquals(analysis.signalOpenAt(), Instant.ofEpochMilli(60 * H4));
    }

    @Test
    void missingGapUnclosedAndInvalidRowsNeverCreateAPlan() {
        List<Candle> gap = new ArrayList<>(series());
        gap.remove(30);
        var missing = WorkbenchStructureCalculator.calculate(INST, gap, CLOSED_AT);
        assertNull(missing.analysis());
        assertTrue(missing.retryable());

        List<Candle> unclosed = new ArrayList<>(series());
        Candle last = unclosed.get(60);
        unclosed.set(60, new Candle(last.datetime(), last.open(), last.high(), last.low(), last.close(),
                last.volume(), last.quoteVolume(), false));
        var notClosed = WorkbenchStructureCalculator.calculate(INST, unclosed, CLOSED_AT);
        assertNull(notClosed.analysis());
        assertTrue(notClosed.retryable());

        List<Candle> conflict = new ArrayList<>(series());
        conflict.add(candle(60, 100, 110, 90, 105, 20));
        var duplicate = WorkbenchStructureCalculator.calculate(INST, conflict, CLOSED_AT);
        assertNull(duplicate.analysis());
        assertFalse(duplicate.retryable());
    }

    @Test
    void sameWindowKeepsOneResultAcrossHistoryLengthsAndOutOfWindowRows() {
        var window = WorkbenchStructureCalculator.calculate(INST, series(1, 61), NEXT_CLOSED_AT);
        assertNotNull(window.analysis());
        var analysis = window.analysis();
        assertEquals(Instant.ofEpochMilli(H4), analysis.inputStartAt());
        assertEquals(61, analysis.inputBars());
        assertEquals(NEXT_CLOSED_AT, analysis.dataCutoffAt());
        assertEquals(Instant.ofEpochMilli(61 * H4), analysis.signalOpenAt());
        assertEquals(64, analysis.inputDigest().length());

        List<Candle> oldestZeroVolume = new ArrayList<>(series(0, 61));
        oldestZeroVolume.set(0, candle(0, 100, 103, 97, 100, 0));

        List<Candle> noisyHistory = new ArrayList<>(series(-138, 61));
        noisyHistory.set(0, candle(-138, 100, 103, 97, 100, 0));
        noisyHistory.set(1, candle(-137, 100, 900, 1, 100, 10));
        noisyHistory.add(new Candle(Instant.ofEpochMilli(-203 * H4).toString(), decimal(100),
                decimal(110), decimal(90), decimal(105), "10", "100", true));
        noisyHistory.add(new Candle(Instant.ofEpochMilli(-202 * H4 + 3_600_000L).toString(),
                decimal(100), decimal(110), decimal(90), decimal(105), "10", "100", true));
        noisyHistory.add(new Candle("not-a-timestamp", decimal(100), decimal(110), decimal(90),
                decimal(105), "10", "100", true));

        List<Candle> future = new ArrayList<>(series(1, 61));
        future.add(candle(62, 100, 120, 80, 110, 999));
        future.add(candle(63, 100, 1000, 1, 999, 1000));

        for (List<Candle> rows : List.of(series(1, 61), series(0, 61), oldestZeroVolume,
                series(-138, 61), noisyHistory, future)) {
            var result = WorkbenchStructureCalculator.calculate(INST, rows, NEXT_CLOSED_AT);
            assertNotNull(result.analysis(), "history length must not change an intact window");
            assertEquals(analysis, result.analysis());
        }
    }

    @Test
    void windowInternalZeroVolumeGapConflictAndAlignmentStillReject() {
        var expected = WorkbenchStructureCalculator.calculate(INST, series(1, 61), NEXT_CLOSED_AT)
                .analysis();

        List<Candle> zeroVolume = new ArrayList<>(series(1, 61));
        zeroVolume.set(30, candle(31, 100, 103, 97, 100, 0));
        var invalid = WorkbenchStructureCalculator.calculate(INST, zeroVolume, NEXT_CLOSED_AT);
        assertNull(invalid.analysis());
        assertFalse(invalid.retryable());
        assertEquals("4H K 线价格或成交量无效。", invalid.rejectionReason());

        List<Candle> gap = new ArrayList<>(series(1, 61));
        gap.remove(30);
        var missing = WorkbenchStructureCalculator.calculate(INST, gap, NEXT_CLOSED_AT);
        assertNull(missing.analysis());
        assertTrue(missing.retryable());
        assertEquals("连续已收盘 4H K 线不足 61 根，等待补齐。", missing.rejectionReason());

        List<Candle> conflict = new ArrayList<>(series(1, 61));
        conflict.add(candle(31, 100, 110, 90, 105, 20));
        var duplicate = WorkbenchStructureCalculator.calculate(INST, conflict, NEXT_CLOSED_AT);
        assertNull(duplicate.analysis());
        assertFalse(duplicate.retryable());
        assertEquals("4H K 线存在冲突的重复记录。", duplicate.rejectionReason());

        List<Candle> misaligned = new ArrayList<>(series(1, 61));
        misaligned.add(new Candle(Instant.ofEpochMilli(31 * H4 + 3_600_000L).toString(),
                decimal(100), decimal(103), decimal(97), decimal(100), "10", "100", true));
        var offset = WorkbenchStructureCalculator.calculate(INST, misaligned, NEXT_CLOSED_AT);
        assertNull(offset.analysis());
        assertFalse(offset.retryable());
        assertEquals("4H K 线时间未对齐。", offset.rejectionReason());

        List<Candle> repeated = new ArrayList<>(series(1, 61));
        repeated.add(candle(31, 100, 103, 97, 100, 10));
        assertEquals(expected,
                WorkbenchStructureCalculator.calculate(INST, repeated, NEXT_CLOSED_AT).analysis());
    }

    @Test
    void windowDigestIsStableForTheSharedFixture() {
        var analysis = WorkbenchStructureCalculator.calculate(INST, series(1, 61), NEXT_CLOSED_AT)
                .analysis();
        assertNotNull(analysis);
        assertEquals("ff5309e8f69048f4a4876904f605cd5be3230f4e9b5fdec6a74a9b6675c04607",
                analysis.inputDigest());
    }

    private List<Candle> series() {
        return series(0, 61);
    }

    private List<Candle> series(int from, int to) {
        List<Candle> rows = new ArrayList<>();
        for (int index = from; index <= to; index++) {
            double high = index % 6 == 3 ? 110 : 103;
            double low = index % 6 == 2 ? 90 : 97;
            rows.add(candle(index, 100, high, low, 100, 10));
        }
        return rows;
    }

    private Candle candle(int index, double open, double high, double low, double close, double volume) {
        return new Candle(Instant.ofEpochMilli(index * H4).toString(), decimal(open), decimal(high),
                decimal(low), decimal(close), decimal(volume).toPlainString(),
                decimal(volume * 10).toPlainString(), true);
    }

    private BigDecimal decimal(double value) {
        return BigDecimal.valueOf(value);
    }
}
