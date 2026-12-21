package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class QuantCapitalEfficiencyTest {
    private static final Instant START = Instant.parse("2026-12-18T00:00:00Z");
    private static final long FROM = START.toEpochMilli();
    private static final long TO = START.plus(Duration.ofHours(1)).toEpochMilli();
    private static final String ACCOUNT = "acct-efficiency";
    private static final String ENVIRONMENT = "DEMO";

    @Test
    void nonEquidistantSnapshotsMatchTheHandCalculationIncludingNegativeIncomeAndZeroMargin() {
        List<QuantCapitalEfficiency.Snapshot> rows = List.of(
                snapshot(-5, "100", true),
                snapshot(10, "200", true),
                snapshot(25, "100", true),
                snapshot(45, "0", true),
                snapshot(60, "0", true));
        QuantCapitalEfficiency.NetIncome income = income(FROM, TO, "-20");
        QuantCapitalEfficiency.Result result = QuantCapitalEfficiency.evaluate(
                FROM, TO, ENVIRONMENT, ACCOUNT, rows, income, Duration.ofMinutes(20).toMillis());

        // 100*10m + 200*15m + 100*20m + 0*15m = 6000 USDT*min over 60m.
        assertDecimal("100", result.averageOccupiedUsdt());
        assertDecimal("3600", result.coverageSeconds());
        assertDecimal("360000", result.capitalTimeUsdtSeconds());
        assertDecimal("100", result.capitalTimeUsdtHours());
        assertDecimal("-0.2", result.efficiencyRatio());
        assertDecimal("-20", result.efficiencyPercent());
        assertTrue(result.coverageComplete());
        assertTrue(result.scopeAligned());
        assertTrue(result.efficiencyAvailable());
        assertFalse(result.zeroMarginCovered());
        assertEquals(4, result.validIntervalCount());
        assertEquals(1, result.zeroMarginIntervalCount());
        assertTrue(result.gaps().isEmpty());
    }

    @Test
    void identicalDuplicatesAreIgnoredButConflictingDuplicatesFailClosed() {
        List<QuantCapitalEfficiency.Snapshot> duplicates = new ArrayList<>(List.of(
                snapshot(-5, "100", true),
                snapshot(10, "200", true),
                snapshot(25, "100", true),
                snapshot(25, "100", true),
                snapshot(45, "0", true),
                snapshot(60, "0", true)));
        QuantCapitalEfficiency.Result clean = QuantCapitalEfficiency.evaluate(
                FROM, TO, ENVIRONMENT, ACCOUNT, duplicates, income(FROM, TO, "-20"),
                Duration.ofMinutes(20).toMillis());
        assertTrue(clean.efficiencyAvailable());
        assertEquals(1, clean.duplicateIgnoredCount());
        assertEquals(5, clean.uniqueSnapshotCount());
        assertDecimal("-20", clean.efficiencyPercent());

        List<QuantCapitalEfficiency.Snapshot> conflicting = new ArrayList<>(duplicates);
        conflicting.add(snapshot(25, "999", true));
        QuantCapitalEfficiency.Result invalid = QuantCapitalEfficiency.evaluate(
                FROM, TO, ENVIRONMENT, ACCOUNT, conflicting, income(FROM, TO, "-20"),
                Duration.ofMinutes(20).toMillis());
        assertFalse(invalid.efficiencyAvailable());
        assertEquals(1, invalid.conflictingDuplicateCount());
        assertTrue(invalid.reasonCodes().contains("CONFLICTING_DUPLICATE_SNAPSHOT"));
        assertNull(invalid.efficiencyRatio());
    }

    @Test
    void missingMarginIsAGapNotZeroAndOnlyCoveredIntervalsContribute() {
        List<QuantCapitalEfficiency.Snapshot> rows = List.of(
                snapshot(-5, "100", true),
                snapshot(10, "200", true),
                snapshot(25, null, false),
                snapshot(45, "100", true),
                snapshot(60, "100", true));
        QuantCapitalEfficiency.Result result = QuantCapitalEfficiency.evaluate(
                FROM, TO, ENVIRONMENT, ACCOUNT, rows, income(FROM, TO, "-20"),
                Duration.ofMinutes(20).toMillis());

        // Valid intervals: 00:00-00:10 at 100, 00:10-00:25 at 200, 00:45-01:00 at 100.
        assertEquals(40 * 60, result.coverageSeconds().intValue());
        assertDecimal("330000", result.capitalTimeUsdtSeconds());
        assertDecimal("137.5", result.averageOccupiedUsdt());
        assertFalse(result.coverageComplete());
        assertFalse(result.scopeAligned());
        assertFalse(result.efficiencyAvailable());
        assertNull(result.efficiencyRatio());
        assertTrue(result.gaps().stream().anyMatch(gap -> gap.reason().equals("MARGIN_UNAVAILABLE")));
        assertTrue(result.reasonCodes().contains("DENOMINATOR_COVERAGE_INCOMPLETE"));
    }

    @Test
    void longGapBreaksCoverageInsteadOfHoldingTheLastMarginAcrossTheOutage() {
        List<QuantCapitalEfficiency.Snapshot> rows = List.of(
                snapshot(-5, "100", true),
                snapshot(5, "100", true),
                snapshot(25, "100", true),
                snapshot(30, "100", true));
        QuantCapitalEfficiency.Result result = QuantCapitalEfficiency.evaluate(
                FROM, TO, ENVIRONMENT, ACCOUNT, rows, income(FROM, TO, "5"),
                Duration.ofMinutes(10).toMillis());

        assertFalse(result.coverageComplete());
        assertFalse(result.efficiencyAvailable());
        assertNull(result.efficiencyRatio());
        assertTrue(result.gaps().stream().anyMatch(gap -> gap.reason().equals("LONG_GAP")
                && gap.fromMs() == START.plus(Duration.ofMinutes(15)).toEpochMilli()
                && gap.toMs() == START.plus(Duration.ofMinutes(25)).toEpochMilli()));
        assertTrue(result.gaps().stream().anyMatch(gap -> gap.reason().equals("SAMPLE_EXPIRED")
                && gap.fromMs() == START.plus(Duration.ofMinutes(40)).toEpochMilli()
                && gap.toMs() == TO));
        assertEquals(1_800, result.coverageSeconds().intValue());
        assertDecimal("100", result.averageOccupiedUsdt());
    }

    @Test
    void expiredTailUsesOriginalSampleTimeInsteadOfClippedWindowLength() {
        long to = START.plus(Duration.ofMinutes(12)).toEpochMilli();
        List<QuantCapitalEfficiency.Snapshot> rows = List.of(snapshot(-10, "100", true));
        QuantCapitalEfficiency.Result result = QuantCapitalEfficiency.evaluate(
                FROM, to, ENVIRONMENT, ACCOUNT, rows, income(FROM, to, "-20"),
                Duration.ofMinutes(20).toMillis());

        assertEquals(600, result.coverageSeconds().intValue());
        assertDecimal("120000", result.expiredMilliseconds());
        assertDecimal("100", result.averageOccupiedUsdt());
        assertFalse(result.coverageComplete());
        assertFalse(result.efficiencyAvailable());
        assertNull(result.efficiencyRatio());
        assertTrue(result.outsideAnchorUsed());
        assertEquals(1, result.validIntervalCount());
        assertEquals(0, result.validMarginSnapshotCount());
        assertEquals(List.of(new QuantCapitalEfficiency.Segment(
                FROM, START.plus(Duration.ofMinutes(10)).toEpochMilli())), result.coveredSegments());
        assertEquals(List.of(new QuantCapitalEfficiency.Gap(
                START.plus(Duration.ofMinutes(10)).toEpochMilli(), to, "SAMPLE_EXPIRED")),
                result.gaps());
        assertTrue(result.reasonCodes().contains("SAMPLE_EXPIRED"));
        assertTrue(result.reasonCodes().contains("DENOMINATOR_COVERAGE_INCOMPLETE"));
    }

    @Test
    void outOfWindowAnchorCoversTheWindowWhenValidityEndsExactlyAtTheCutoff() {
        long to = START.plus(Duration.ofMinutes(10)).toEpochMilli();
        List<QuantCapitalEfficiency.Snapshot> rows = List.of(snapshot(-10, "100", true));
        QuantCapitalEfficiency.Result result = QuantCapitalEfficiency.evaluate(
                FROM, to, ENVIRONMENT, ACCOUNT, rows, income(FROM, to, "-20"),
                Duration.ofMinutes(20).toMillis());

        assertEquals(600, result.coverageSeconds().intValue());
        assertDecimal("0", result.expiredMilliseconds());
        assertTrue(result.coverageComplete());
        assertTrue(result.scopeAligned());
        assertTrue(result.efficiencyAvailable());
        assertTrue(result.outsideAnchorUsed());
        assertTrue(result.gaps().isEmpty());
        assertDecimal("-0.2", result.efficiencyRatio());
    }

    @Test
    void anchorOlderThanMaximumSampleAgeCannotCoverAnEmptyWindow() {
        long to = START.plus(Duration.ofMinutes(10)).toEpochMilli();
        List<QuantCapitalEfficiency.Snapshot> rows = List.of(snapshot(-21, "100", true));
        QuantCapitalEfficiency.Result result = QuantCapitalEfficiency.evaluate(
                FROM, to, ENVIRONMENT, ACCOUNT, rows, income(FROM, to, "-20"),
                Duration.ofMinutes(20).toMillis());

        assertFalse(result.coverageComplete());
        assertFalse(result.efficiencyAvailable());
        assertDecimal("0", result.coverageSeconds());
        assertEquals(1, result.gaps().size());
        assertEquals("NO_LEFT_ANCHOR", result.gaps().getFirst().reason());
        assertEquals(FROM, result.gaps().getFirst().fromMs());
        assertEquals(to, result.gaps().getFirst().toMs());
    }

    @Test
    void emptyObservationsProduceOnePartitioningGapWithoutOverlap() {
        QuantCapitalEfficiency.Result result = QuantCapitalEfficiency.evaluate(
                FROM, TO, ENVIRONMENT, ACCOUNT, List.of(), income(FROM, TO, "5"),
                Duration.ofMinutes(20).toMillis());

        assertEquals(1, result.gaps().size());
        assertEquals("NO_LEFT_ANCHOR", result.gaps().getFirst().reason());
        assertEquals(FROM, result.gaps().getFirst().fromMs());
        assertEquals(TO, result.gaps().getFirst().toMs());
        assertDecimal("0", result.coverageSeconds());
        assertDecimal("3600000", result.expiredMilliseconds());
        assertTrue(result.coveredSegments().isEmpty());
        assertNull(result.capitalTimeUsdtSeconds());
        assertNull(result.capitalTimeUsdtHours());
        assertNull(result.averageOccupiedUsdt());
        assertFalse(result.coverageComplete());
        assertFalse(result.efficiencyAvailable());
    }

    @Test
    void recomputingTheSameWindowIsStableAndOrderIndependent() {
        List<QuantCapitalEfficiency.Snapshot> forward = List.of(
                snapshot(-10, "100", true),
                snapshot(10, "200", true),
                snapshot(30, "50", true));
        List<QuantCapitalEfficiency.Snapshot> reversed = List.of(
                forward.get(2), forward.get(1), forward.get(0));

        QuantCapitalEfficiency.Result first = QuantCapitalEfficiency.evaluate(
                FROM, TO, ENVIRONMENT, ACCOUNT, forward, income(FROM, TO, "25"),
                Duration.ofMinutes(40).toMillis());
        QuantCapitalEfficiency.Result second = QuantCapitalEfficiency.evaluate(
                FROM, TO, ENVIRONMENT, ACCOUNT, reversed, income(FROM, TO, "25"),
                Duration.ofMinutes(40).toMillis());

        assertEquals(first, second);
        assertTrue(first.coverageComplete());
        assertTrue(first.efficiencyAvailable());
        assertDecimal("3600", first.coverageSeconds());
        assertTrue(first.expiredMilliseconds().compareTo(BigDecimal.ZERO) == 0);
    }

    @Test
    void zeroOccupationIsVerifiedCoverageButTheDenominatorCannotProduceAnEfficiency() {
        List<QuantCapitalEfficiency.Snapshot> rows = List.of(
                snapshot(-5, "0", true),
                snapshot(30, "0", true),
                snapshot(60, "0", true));
        QuantCapitalEfficiency.Result result = QuantCapitalEfficiency.evaluate(
                FROM, TO, ENVIRONMENT, ACCOUNT, rows, income(FROM, TO, "12"),
                Duration.ofMinutes(40).toMillis());

        assertTrue(result.coverageComplete());
        assertTrue(result.zeroDenominator());
        assertTrue(result.zeroMarginCovered());
        assertFalse(result.efficiencyAvailable());
        assertNull(result.efficiencyRatio());
        assertDecimal("0", result.averageOccupiedUsdt());
        assertTrue(result.reasonCodes().contains("ZERO_AVERAGE_OCCUPIED_CAPITAL"));
    }

    @Test
    void transferOnlyNetIncomeIsZeroAndMismatchedRangesNeverProduceEfficiency() {
        List<QuantCapitalEfficiency.Snapshot> rows = List.of(
                snapshot(-5, "100", true),
                snapshot(30, "100", true),
                snapshot(60, "100", true));
        QuantCapitalEfficiency.NetIncome transferOnly = new QuantCapitalEfficiency.NetIncome(
                FROM, TO, ENVIRONMENT, ACCOUNT, "USDT", true, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("1000"), BigDecimal.ZERO,
                new BigDecimal("1000"), 0, 0, 0, 1, 0, "sha256:" + "a".repeat(64), "OK");
        QuantCapitalEfficiency.Result zeroNet = QuantCapitalEfficiency.evaluate(
                FROM, TO, ENVIRONMENT, ACCOUNT, rows, transferOnly, Duration.ofMinutes(40).toMillis());
        assertTrue(zeroNet.efficiencyAvailable());
        assertDecimal("0", zeroNet.netRealizedPnl());
        assertDecimal("0", zeroNet.efficiencyRatio());

        QuantCapitalEfficiency.NetIncome wrongRange = income(
                FROM, TO - 1_000, "-20");
        QuantCapitalEfficiency.Result mismatch = QuantCapitalEfficiency.evaluate(
                FROM, TO, ENVIRONMENT, ACCOUNT, rows, wrongRange, Duration.ofMinutes(40).toMillis());
        assertFalse(mismatch.scopeAligned());
        assertFalse(mismatch.efficiencyAvailable());
        assertNull(mismatch.efficiencyRatio());
        assertNull(mismatch.netRealizedPnl());
        assertTrue(mismatch.reasonCodes().contains("INCOME_RANGE_MISMATCH"));
    }

    @Test
    void foreignAccountOrEnvironmentRowsAreNeverIncluded() {
        QuantCapitalEfficiency.Snapshot foreignAccount = new QuantCapitalEfficiency.Snapshot(
                FROM - 300_000, FROM - 300_000, ENVIRONMENT, "other-account", "USDT",
                new BigDecimal("100"), true);
        QuantCapitalEfficiency.Snapshot foreignEnvironment = new QuantCapitalEfficiency.Snapshot(
                FROM - 300_000, FROM - 300_000, "REAL", ACCOUNT, "USDT",
                new BigDecimal("100"), true);
        QuantCapitalEfficiency.Snapshot foreignCurrency = new QuantCapitalEfficiency.Snapshot(
                FROM - 300_000, FROM - 300_000, ENVIRONMENT, ACCOUNT, "USD",
                new BigDecimal("100"), true);
        List<QuantCapitalEfficiency.Snapshot> rows = List.of(
                foreignAccount, foreignEnvironment, foreignCurrency,
                snapshot(30, "100", true), snapshot(60, "100", true));
        QuantCapitalEfficiency.Result result = QuantCapitalEfficiency.evaluate(
                FROM, TO, ENVIRONMENT, ACCOUNT, rows, income(FROM, TO, "5"),
                Duration.ofMinutes(40).toMillis());
        assertFalse(result.efficiencyAvailable());
        assertTrue(result.reasonCodes().contains("SNAPSHOT_SCOPE_MISMATCH"));
    }

    private static QuantCapitalEfficiency.Snapshot snapshot(long minute, String margin, boolean complete) {
        long sampledAt = START.plus(Duration.ofMinutes(minute)).toEpochMilli();
        return new QuantCapitalEfficiency.Snapshot(sampledAt, sampledAt, ENVIRONMENT, ACCOUNT, "USDT",
                margin == null ? null : new BigDecimal(margin), complete);
    }

    private static QuantCapitalEfficiency.NetIncome income(long from, long to, String net) {
        BigDecimal amount = new BigDecimal(net);
        return new QuantCapitalEfficiency.NetIncome(from, to, ENVIRONMENT, ACCOUNT, "USDT", true,
                amount, amount, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, BigDecimal.ZERO, 1, 1, 0, 0, 0,
                "sha256:" + "b".repeat(64), "OK");
    }

    private static void assertDecimal(String expected, BigDecimal actual) {
        assertNotNull(actual);
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                () -> "expected " + expected + " but was " + actual);
    }
}
