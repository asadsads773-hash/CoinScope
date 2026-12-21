package com.stockvision.quant;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;

/**
 * Time-weighted occupied-capital calculation. A complete-margin sample applies from its original
 * sampling instant until the next sample timestamp or the configured maximum sample age, whichever
 * comes first. The remaining span is an explicit expired gap, never zero and never interpolated.
 */
final class QuantCapitalEfficiency {
    static final String SCOPE = "ACCOUNT_CAPITAL_EFFICIENCY";
    static final String CURRENCY = "USDT";
    static final String DEFINITION = "资金占用定义为账户级 USDT 线性永续已占用初始保证金（OKX 余额明细 imr）；"
            + "不含权益、可用资金、名义敞口或浮动盈亏。";
    static final String INTERVAL_RULE = "有效保证金快照从原始采样时刻起，至下一采样时刻或最大允许时效止按左闭右开持有；"
            + "单个样本的占用额仅乘以其有效秒数，超过有效截止的部分单独标记为过期段。"
            + "保证金缺失、重复编号冲突或首尾无法锚定时记为缺口；零保证金是已核验数值，缺失保证金不按零处理。";
    static final String FORMULA =
            "averageOccupiedCapital = SUM(marginUsed * effectiveDurationSeconds) / SUM(effectiveDurationSeconds)";
    static final String EFFICIENCY_FORMULA =
            "intervalEfficiency = netRealizedPnl / averageOccupiedCapital; no annualization";
    private static final BigDecimal MILLIS_PER_SECOND = new BigDecimal("1000");
    private static final BigDecimal MILLIS_PER_HOUR = new BigDecimal("3600000");
    private static final BigDecimal HUNDRED = new BigDecimal("100");
    private static final int SCALE = 18;

    record Snapshot(long bucketStartMs, long sampledAtMs, String environment, String accountId,
                    String currency, BigDecimal marginUsedUsdt, boolean marginComplete) { }

    record IncomeWatermark(String syncStatus, String syncPhase, boolean committed, boolean reused,
                           boolean queryCovered, Long windowFromMs, Long windowToMs,
                           Long coveredFromMs, Long coveredToMs, String runId, String reasonCode) {
        static IncomeWatermark unavailable(String status, String reasonCode) {
            return new IncomeWatermark(status, null, false, false, false,
                    null, null, null, null, null, reasonCode);
        }
    }

    record NetIncome(long fromMs, long toMs, String environment, String accountId, String currency,
                     boolean complete, BigDecimal netRealizedPnl, BigDecimal grossRealizedPnl,
                     BigDecimal tradingFees, BigDecimal fundingPnl, BigDecimal transferIn,
                     BigDecimal transferOut, BigDecimal netExternalFlow, int billCount,
                     int tradeBillCount, int fundingBillCount, int transferBillCount,
                     int unclassifiedBillCount, String billSetDigest, String reasonCode,
                     IncomeWatermark watermark) {
        NetIncome(long fromMs, long toMs, String environment, String accountId, String currency,
                  boolean complete, BigDecimal netRealizedPnl, BigDecimal grossRealizedPnl,
                  BigDecimal tradingFees, BigDecimal fundingPnl, BigDecimal transferIn,
                  BigDecimal transferOut, BigDecimal netExternalFlow, int billCount,
                  int tradeBillCount, int fundingBillCount, int transferBillCount,
                  int unclassifiedBillCount, String billSetDigest, String reasonCode) {
            this(fromMs, toMs, environment, accountId, currency, complete, netRealizedPnl,
                    grossRealizedPnl, tradingFees, fundingPnl, transferIn, transferOut,
                    netExternalFlow, billCount, tradeBillCount, fundingBillCount, transferBillCount,
                    unclassifiedBillCount, billSetDigest, reasonCode,
                    IncomeWatermark.unavailable("UNKNOWN", reasonCode));
        }

        static NetIncome unavailable(long fromMs, long toMs, String environment, String accountId,
                                     String currency, String reasonCode) {
            return unavailable(fromMs, toMs, environment, accountId, currency, reasonCode,
                    IncomeWatermark.unavailable("UNKNOWN", reasonCode));
        }

        static NetIncome unavailable(long fromMs, long toMs, String environment, String accountId,
                                     String currency, String reasonCode, IncomeWatermark watermark) {
            return new NetIncome(fromMs, toMs, environment, accountId, currency, false,
                    null, null, null, null, null, null, null, 0, 0, 0, 0, 0, null, reasonCode,
                    watermark);
        }
    }

    record Gap(long fromMs, long toMs, String reason) { }

    record Segment(long fromMs, long toMs) { }

    record Result(boolean coverageComplete, boolean scopeAligned, boolean complete,
                  boolean efficiencyAvailable, boolean zeroDenominator, boolean zeroMarginCovered,
                  BigDecimal coverageMilliseconds, BigDecimal coverageSeconds, BigDecimal coverageRatio,
                  BigDecimal expiredMilliseconds,
                  BigDecimal capitalTimeUsdtMilliseconds, BigDecimal capitalTimeUsdtSeconds,
                  BigDecimal capitalTimeUsdtHours, BigDecimal averageOccupiedUsdt,
                  BigDecimal netRealizedPnl, BigDecimal efficiencyRatio, BigDecimal efficiencyPercent,
                  int inputSnapshotCount, int uniqueSnapshotCount, int validMarginSnapshotCount,
                  int duplicateIgnoredCount, int conflictingDuplicateCount, int validIntervalCount,
                  int zeroMarginIntervalCount, boolean outsideAnchorUsed,
                  List<Segment> coveredSegments, List<Gap> gaps, List<String> reasonCodes) { }

    private QuantCapitalEfficiency() { }

    static Result evaluate(long fromMs, long toMs, String environment, String accountId,
                           List<Snapshot> observations, NetIncome income, long maxGapMs) {
        if (fromMs >= toMs || maxGapMs <= 0) {
            throw new IllegalArgumentException("Capital efficiency window and max gap must be positive.");
        }
        Set<String> reasons = new LinkedHashSet<>();
        List<Gap> gaps = new ArrayList<>();
        int duplicateIgnored = 0;
        int conflictingDuplicates = 0;
        boolean integrityValid = true;
        String integrityFailure = "SNAPSHOT_SCOPE_MISMATCH";
        TreeMap<Long, Snapshot> byBucket = new TreeMap<>();
        TreeMap<Long, Snapshot> bySampleTime = new TreeMap<>();
        int inputCount = observations == null ? 0 : observations.size();

        if (observations != null) {
            for (Snapshot row : observations) {
                if (row == null || row.sampledAtMs() <= 0
                        || !environment.equals(row.environment())
                        || !accountId.equals(row.accountId())
                        || !CURRENCY.equals(row.currency())) {
                    integrityValid = false;
                    integrityFailure = "SNAPSHOT_SCOPE_MISMATCH";
                    reasons.add("SNAPSHOT_SCOPE_MISMATCH");
                    continue;
                }
                Snapshot existing = byBucket.putIfAbsent(row.bucketStartMs(), row);
                if (existing != null) {
                    if (sameSnapshot(existing, row)) {
                        duplicateIgnored++;
                    } else {
                        conflictingDuplicates++;
                        integrityValid = false;
                        integrityFailure = "CONFLICTING_DUPLICATE_SNAPSHOT";
                        reasons.add("CONFLICTING_DUPLICATE_SNAPSHOT");
                    }
                    continue;
                }
                Snapshot sameTime = bySampleTime.putIfAbsent(row.sampledAtMs(), row);
                if (sameTime != null && !sameSnapshot(sameTime, row)) {
                    conflictingDuplicates++;
                    integrityValid = false;
                    integrityFailure = "CONFLICTING_DUPLICATE_SNAPSHOT";
                    reasons.add("CONFLICTING_DUPLICATE_SNAPSHOT");
                }
            }
        }

        if (!integrityValid) {
            gaps.add(new Gap(fromMs, toMs, integrityFailure));
        }

        List<Snapshot> unique = new ArrayList<>(byBucket.values());
        unique.sort(Comparator.comparingLong(Snapshot::sampledAtMs)
                .thenComparingLong(Snapshot::bucketStartMs));
        List<Snapshot> relevant = new ArrayList<>();
        for (Snapshot row : unique) {
            if (row.sampledAtMs() <= toMs && row.sampledAtMs() >= fromMs - maxGapMs) relevant.add(row);
        }

        List<Snapshot> rows = new ArrayList<>();
        boolean outsideAnchorUsed = false;
        if (integrityValid) {
            int anchorIndex = -1;
            for (int index = 0; index < relevant.size(); index++) {
                if (relevant.get(index).sampledAtMs() <= fromMs) anchorIndex = index;
                else break;
            }
            Snapshot anchor = anchorIndex >= 0 ? relevant.get(anchorIndex) : null;
            boolean anchorUsable = anchor != null && validMargin(anchor)
                    && fromMs - anchor.sampledAtMs() <= maxGapMs;
            if (anchorUsable) {
                rows.add(anchor);
                outsideAnchorUsed = anchor.sampledAtMs() < fromMs;
                for (int index = anchorIndex + 1; index < relevant.size(); index++) {
                    rows.add(relevant.get(index));
                }
            } else {
                for (Snapshot row : relevant) {
                    if (row.sampledAtMs() > fromMs) rows.add(row);
                }
                long firstTimestamp = rows.isEmpty() ? toMs
                        : Math.min(toMs, rows.getFirst().sampledAtMs());
                if (firstTimestamp > fromMs) {
                    String reason = anchor == null ? "NO_LEFT_ANCHOR"
                            : !validMargin(anchor) ? "MARGIN_UNAVAILABLE"
                            : "LEFT_EDGE_GAP";
                    addGap(gaps, reasons, fromMs, firstTimestamp, reason);
                }
            }
        }

        BigDecimal weighted = BigDecimal.ZERO;
        long coverageMillis = 0;
        int validIntervals = 0;
        int zeroMarginIntervals = 0;
        int validSnapshots = 0;
        List<Segment> coveredSegments = new ArrayList<>();
        for (Snapshot row : relevant) {
            if (row.sampledAtMs() >= fromMs && row.sampledAtMs() < toMs && validMargin(row)) {
                validSnapshots++;
            }
        }

        if (integrityValid) {
            for (int index = 0; index + 1 < rows.size(); index++) {
                Snapshot current = rows.get(index);
                Snapshot next = rows.get(index + 1);
                long start = Math.max(fromMs, current.sampledAtMs());
                long end = Math.min(toMs, next.sampledAtMs());
                if (end <= start) continue;
                if (!validMargin(current)) {
                    addGap(gaps, reasons, start, end, "MARGIN_UNAVAILABLE");
                } else {
                    Coverage coverage = coverWithAge(current, start, end, maxGapMs, "LONG_GAP",
                            coveredSegments, gaps, reasons);
                    weighted = weighted.add(coverage.weightedUsdtMilliseconds());
                    coverageMillis += coverage.coveredMilliseconds();
                    if (coverage.coveredMilliseconds() > 0) validIntervals++;
                    if (coverage.zeroMarginCovered()) zeroMarginIntervals++;
                }
            }
            if (!rows.isEmpty()) {
                Snapshot last = rows.getLast();
                if (last.sampledAtMs() < toMs) {
                    long start = Math.max(fromMs, last.sampledAtMs());
                    if (toMs > start) {
                        if (!validMargin(last)) {
                            addGap(gaps, reasons, start, toMs, "MARGIN_UNAVAILABLE");
                        } else {
                            Coverage coverage = coverWithAge(last, start, toMs, maxGapMs,
                                    "SAMPLE_EXPIRED", coveredSegments, gaps, reasons);
                            weighted = weighted.add(coverage.weightedUsdtMilliseconds());
                            coverageMillis += coverage.coveredMilliseconds();
                            if (coverage.coveredMilliseconds() > 0) validIntervals++;
                            if (coverage.zeroMarginCovered()) zeroMarginIntervals++;
                        }
                    }
                }
            } else if (gaps.isEmpty() && fromMs < toMs) {
                addGap(gaps, reasons, fromMs, toMs, "NO_SNAPSHOT");
            }
        }

        long windowMillis = toMs - fromMs;
        long expiredMillis = gaps.stream().mapToLong(gap -> gap.toMs() - gap.fromMs()).sum();
        boolean partitionValid = integrityValid && coverageMillis + expiredMillis == windowMillis;
        if (!partitionValid) {
            reasons.add("COVERAGE_PARTITION_INVALID");
        }
        boolean coverageComplete = partitionValid && gaps.isEmpty() && coverageMillis == windowMillis;
        if (!coverageComplete) {
            reasons.add("DENOMINATOR_COVERAGE_INCOMPLETE");
        }
        if (coverageMillis == 0) {
            reasons.add("NO_VALID_MARGIN_INTERVAL");
        }
        if (validIntervals == 0) {
            reasons.add("INSUFFICIENT_SAMPLES");
        }

        BigDecimal coverageMs = BigDecimal.valueOf(coverageMillis);
        BigDecimal coverageSeconds = coverageMs.divide(MILLIS_PER_SECOND, SCALE, RoundingMode.HALF_UP);
        BigDecimal coverageRatio = BigDecimal.valueOf(coverageMillis)
                .divide(BigDecimal.valueOf(windowMillis), SCALE, RoundingMode.HALF_UP);
        BigDecimal expiredMs = BigDecimal.valueOf(expiredMillis);
        boolean hasCoverage = coverageMillis > 0;
        BigDecimal capitalTimeMs = hasCoverage ? weighted.setScale(SCALE, RoundingMode.HALF_UP) : null;
        BigDecimal capitalTimeSeconds = hasCoverage
                ? weighted.divide(MILLIS_PER_SECOND, SCALE, RoundingMode.HALF_UP) : null;
        BigDecimal capitalTimeHours = hasCoverage
                ? weighted.divide(MILLIS_PER_HOUR, SCALE, RoundingMode.HALF_UP) : null;
        BigDecimal average = hasCoverage
                ? weighted.divide(coverageMs, SCALE, RoundingMode.HALF_UP) : null;

        boolean incomeScopeMatches = income != null
                && income.fromMs() == fromMs && income.toMs() == toMs
                && environment.equals(income.environment())
                && accountId.equals(income.accountId())
                && CURRENCY.equals(income.currency());
        if (income == null) {
            reasons.add("INCOME_READING_UNAVAILABLE");
        } else if (!incomeScopeMatches) {
            reasons.add("INCOME_RANGE_MISMATCH");
        } else if (!income.complete() || income.netRealizedPnl() == null) {
            reasons.add(income.reasonCode() == null || income.reasonCode().isBlank()
                    ? "INCOME_INCOMPLETE" : income.reasonCode());
        }
        boolean incomeAligned = incomeScopeMatches && income.complete() && income.netRealizedPnl() != null;
        boolean scopeAligned = coverageComplete && incomeAligned;
        boolean zeroDenominator = coverageMillis > 0 && average != null && average.signum() == 0;
        if (zeroDenominator) reasons.add("ZERO_AVERAGE_OCCUPIED_CAPITAL");
        boolean efficiencyAvailable = scopeAligned && average != null && average.signum() > 0;
        BigDecimal efficiencyRatio = efficiencyAvailable
                ? income.netRealizedPnl().divide(average, SCALE, RoundingMode.HALF_UP) : null;
        BigDecimal efficiencyPercent = efficiencyRatio == null
                ? null : efficiencyRatio.multiply(HUNDRED).setScale(SCALE, RoundingMode.HALF_UP);
        boolean zeroMarginCovered = coverageMillis > 0 && weighted.signum() == 0;

        return new Result(coverageComplete, scopeAligned, scopeAligned, efficiencyAvailable,
                zeroDenominator, zeroMarginCovered, coverageMs, coverageSeconds, coverageRatio, expiredMs,
                capitalTimeMs, capitalTimeSeconds, capitalTimeHours, average,
                incomeAligned ? income.netRealizedPnl() : null,
                efficiencyRatio, efficiencyPercent, inputCount, unique.size(), validSnapshots,
                duplicateIgnored, conflictingDuplicates, validIntervals, zeroMarginIntervals,
                outsideAnchorUsed, List.copyOf(coveredSegments), List.copyOf(gaps),
                List.copyOf(reasons));
    }

    private record Coverage(BigDecimal weightedUsdtMilliseconds, long coveredMilliseconds,
                            boolean zeroMarginCovered) { }

    private static Coverage coverWithAge(Snapshot sample, long startMs, long endMs, long maxAgeMs,
                                         String expiredReason, List<Segment> coveredSegments,
                                         List<Gap> gaps, Set<String> reasons) {
        long validUntilMs = endMs - sample.sampledAtMs() <= maxAgeMs
                ? endMs : sample.sampledAtMs() + maxAgeMs;
        long coveredEndMs = Math.min(endMs, Math.max(startMs, validUntilMs));
        long coveredMs = Math.max(0, coveredEndMs - startMs);
        if (coveredMs > 0) {
            addCovered(coveredSegments, startMs, coveredEndMs);
        }
        if (coveredEndMs < endMs) {
            addGap(gaps, reasons, coveredEndMs, endMs, expiredReason);
        }
        BigDecimal weighted = sample.marginUsedUsdt().multiply(BigDecimal.valueOf(coveredMs));
        return new Coverage(weighted, coveredMs, coveredMs > 0 && sample.marginUsedUsdt().signum() == 0);
    }

    private static boolean validMargin(Snapshot row) {
        return row.marginComplete() && row.marginUsedUsdt() != null
                && row.marginUsedUsdt().signum() >= 0;
    }

    private static boolean sameSnapshot(Snapshot left, Snapshot right) {
        return left.sampledAtMs() == right.sampledAtMs()
                && left.environment().equals(right.environment())
                && left.accountId().equals(right.accountId())
                && left.currency().equals(right.currency())
                && left.marginComplete() == right.marginComplete()
                && (left.marginUsedUsdt() == null ? right.marginUsedUsdt() == null
                : right.marginUsedUsdt() != null
                && left.marginUsedUsdt().compareTo(right.marginUsedUsdt()) == 0);
    }

    private static void addGap(List<Gap> gaps, Set<String> reasons, long fromMs, long toMs, String reason) {
        reasons.add(reason);
        Gap previous = gaps.isEmpty() ? null : gaps.getLast();
        if (previous != null && previous.reason().equals(reason) && previous.toMs() == fromMs) {
            gaps.set(gaps.size() - 1, new Gap(previous.fromMs(), toMs, reason));
        } else {
            gaps.add(new Gap(fromMs, toMs, reason));
        }
    }

    private static void addCovered(List<Segment> segments, long fromMs, long toMs) {
        if (toMs <= fromMs) return;
        Segment previous = segments.isEmpty() ? null : segments.getLast();
        if (previous != null && previous.toMs() == fromMs) {
            segments.set(segments.size() - 1, new Segment(previous.fromMs(), toMs));
        } else {
            segments.add(new Segment(fromMs, toMs));
        }
    }
}
