package com.stockvision.crypto;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * Evaluates one persisted 07/08 observation against later closed 4H bars.
 *
 * Signal generation reads only the frozen observation and the 61 closed bars
 * ending at its data cutoff. Forward bars are used for research evaluation
 * only, never to derive the zone or trigger.
 */
final class PriceBehaviorEvaluator {
    static final String VERSION = "price-behavior-v1";
    static final String TRIGGER_LONG = "SUPPORT_RECLAIM_LONG";
    static final String TRIGGER_SHORT = "RESISTANCE_REJECT_SHORT";
    static final String TRIGGER_NONE = "NONE";
    static final long BAR_MS = WorkbenchStructureCalculator.FOUR_HOURS;
    static final int INPUT_BARS = 61;
    static final int MIN_HORIZON = 1;
    static final int MAX_HORIZON = 24;

    enum Outcome {
        BREAKOUT, INVALIDATED, REVERSED, UNRESOLVED, PENDING, DATA_GAP, NO_SIGNAL, REJECTED, UNVERIFIED
    }

    record Zone(double center, double lower, double upper, int count) {
        boolean valid() {
            return Double.isFinite(center) && Double.isFinite(lower) && Double.isFinite(upper)
                    && lower > 0 && center > 0 && upper > 0
                    && lower <= center && center <= upper && count >= 0;
        }
    }

    record Plan(String direction, double trigger, double invalid, double target, boolean confirmed) {
        boolean usable() {
            return Double.isFinite(trigger) && Double.isFinite(invalid) && Double.isFinite(target)
                    && trigger > 0 && invalid > 0 && target > 0
                    && (invalid < trigger && trigger < target || target < trigger && trigger < invalid);
        }
    }

    record SourceObservation(long id, String instId, String timeframe, Instant dataCutoffAt, Instant observedAt,
            String zoneVersion, String source, String inputDigest, String status, String direction,
            String rejectionReason, String payloadJson, Zone support, Zone resistance, Zone baseSupport,
            Zone baseResistance, Plan longPlan, Plan shortPlan, Instant signalOpenAt) { }

    record InputWindow(Instant startAt, Instant endAt, int bars, String digest, String rebuildStatus) { }

    record Evaluation(SourceObservation observation, boolean triggered, String direction, String triggerType,
            InputWindow inputWindow, Instant windowStartAt, Instant windowEndAt, int horizonBars,
            boolean windowComplete, int barsAvailable, Outcome outcome, String outcomeDetail,
            Instant resolvedAt, Integer barsToResolution, Double signalClose,
            Double maxFavorableExcursion, Double maxAdverseExcursion, Double forwardReturn,
            String dataSource) { }

    private PriceBehaviorEvaluator() { }

    static Evaluation evaluate(SourceObservation observation, List<Candle> latestClosedBars,
            int horizonBars, String dataSource) {
        if (observation == null || observation.dataCutoffAt() == null || horizonBars < MIN_HORIZON
                || horizonBars > MAX_HORIZON) {
            throw new IllegalArgumentException("Invalid price behavior evaluation request");
        }
        long cutoff = observation.dataCutoffAt().toEpochMilli();
        IndexedCandles indexed = index(latestClosedBars);
        Rebuild rebuild = rebuild(observation, indexed.bars(), cutoff);
        InputWindow inputWindow = new InputWindow(
                observation.dataCutoffAt().minusMillis(INPUT_BARS * BAR_MS),
                observation.dataCutoffAt(), INPUT_BARS, rebuild.digest(), rebuild.status());
        Instant windowStart = observation.dataCutoffAt();
        Instant windowEnd = Instant.ofEpochMilli(cutoff + horizonBars * BAR_MS);

        if (!"MATCHED".equals(rebuild.status()) && digestRequired(observation.status())) {
            String detail = "原始 61 根 4H 输入待核验（" + rebuild.status() + "）："
                    + (rebuild.reason() == null ? "无法重建原摘要。" : rebuild.reason());
            return new Evaluation(observation, false, validDirection(observation.direction()), TRIGGER_NONE,
                    inputWindow, windowStart, windowEnd, horizonBars, false, 0, Outcome.UNVERIFIED, detail,
                    null, null, null, null, null, null, dataSource);
        }

        Plan plan = plan(observation);
        boolean triggered = "OPPORTUNITY".equals(observation.status())
                && ("LONG".equals(observation.direction()) || "SHORT".equals(observation.direction()))
                && plan != null && observation.direction().equals(plan.direction())
                && plan.confirmed() && plan.usable()
                && observation.support() != null && observation.support().valid()
                && observation.resistance() != null && observation.resistance().valid();
        if (!triggered) {
            Outcome outcome = "REJECTED".equals(observation.status()) || "UNAVAILABLE".equals(observation.status())
                    ? Outcome.REJECTED : Outcome.NO_SIGNAL;
            String detail = observation.rejectionReason() == null || observation.rejectionReason().isBlank()
                    ? outcome == Outcome.NO_SIGNAL ? "原观察没有确认的方向计划。" : "原观察被拒绝或数据不可用。"
                    : observation.rejectionReason();
            return new Evaluation(observation, false, validDirection(observation.direction()), TRIGGER_NONE,
                    inputWindow, windowStart, windowEnd,
                    horizonBars, false, 0, outcome, detail, null, null, null, null, null, null, dataSource);
        }

        int sign = "LONG".equals(observation.direction()) ? 1 : -1;
        String triggerType = sign == 1 ? TRIGGER_LONG : TRIGGER_SHORT;
        IndexedBar signalSlot = indexed.bars().get(cutoff - BAR_MS);
        Bar signalBar = signalSlot == null || !signalSlot.valid() ? null : signalSlot.bar();
        double entry = signalBar == null ? Double.NaN : signalBar.close;

        List<Bar> forward = new ArrayList<>();
        boolean gap = false;
        Instant gapAt = null;
        String gapReason = null;
        if (indexed.latestDeclaredOpen() != null) {
            for (int index = 0; index < horizonBars; index++) {
                long expectedOpen = cutoff + index * BAR_MS;
                if (expectedOpen > indexed.latestDeclaredOpen()) break;
                IndexedBar slot = indexed.bars().get(expectedOpen);
                if (slot == null) {
                    gap = true;
                    gapAt = Instant.ofEpochMilli(expectedOpen);
                    gapReason = "缺少已收盘 K 线";
                    break;
                }
                if (!slot.valid()) {
                    gap = true;
                    gapAt = Instant.ofEpochMilli(expectedOpen);
                    gapReason = slot.problem();
                    break;
                }
                forward.add(slot.bar());
            }
        }
        boolean windowComplete = !gap && forward.size() == horizonBars;

        Outcome outcome = null;
        Instant resolvedAt = null;
        Integer barsToResolution = null;
        int evaluated = 0;
        for (Bar bar : forward) {
            evaluated++;
            if (sign > 0) {
                if (bar.close >= plan.target()) {
                    outcome = Outcome.BREAKOUT;
                } else if (bar.close <= plan.invalid()) {
                    outcome = Outcome.INVALIDATED;
                } else if (bar.close < plan.trigger()) {
                    outcome = Outcome.REVERSED;
                }
            } else {
                if (bar.close <= plan.target()) {
                    outcome = Outcome.BREAKOUT;
                } else if (bar.close >= plan.invalid()) {
                    outcome = Outcome.INVALIDATED;
                } else if (bar.close > plan.trigger()) {
                    outcome = Outcome.REVERSED;
                }
            }
            if (outcome != null) {
                resolvedAt = Instant.ofEpochMilli(bar.open + BAR_MS);
                barsToResolution = evaluated;
                break;
            }
        }
        List<Bar> measured = outcome != null ? forward.subList(0, evaluated) : forward;
        Double mfe = null;
        Double mae = null;
        Double forwardReturn = null;
        if (Double.isFinite(entry) && entry > 0 && !measured.isEmpty() && !(gap && outcome == null)) {
            double high = measured.stream().mapToDouble(Bar::high).max().orElseThrow();
            double low = measured.stream().mapToDouble(Bar::low).min().orElseThrow();
            double lastClose = measured.getLast().close;
            mfe = sign > 0 ? high / entry - 1 : 1 - low / entry;
            mae = sign > 0 ? low / entry - 1 : 1 - high / entry;
            forwardReturn = (lastClose / entry - 1) * sign;
        }
        if (outcome == null) {
            outcome = gap ? Outcome.DATA_GAP : windowComplete ? Outcome.UNRESOLVED : Outcome.PENDING;
        }
        String detail = detail(outcome, gapAt, gapReason, resolvedAt, plan, entry);
        return new Evaluation(observation, true, observation.direction(), triggerType, inputWindow, windowStart,
                windowEnd, horizonBars, windowComplete, forward.size(), outcome, detail, resolvedAt,
                barsToResolution, Double.isFinite(entry) ? entry : null, mfe, mae, forwardReturn, dataSource);
    }

    private static String detail(Outcome outcome, Instant gapAt, String gapReason, Instant resolvedAt,
            Plan plan, double entry) {
        return switch (outcome) {
            case BREAKOUT -> "窗口内收盘达到目标 " + number(plan.target()) + "（" + resolvedAt + "）。";
            case INVALIDATED -> "窗口内收盘越过失效位 " + number(plan.invalid()) + "（" + resolvedAt + "）。";
            case REVERSED -> "窗口内收盘回破触发位 " + number(plan.trigger()) + "（" + resolvedAt + "）。";
            case UNRESOLVED -> "完整窗口内未触及目标、失效位或触发位。";
            case PENDING -> "前瞻窗口尚未走满，暂不计入已结统计。";
            case DATA_GAP -> "前瞻窗口数据缺口：" + gapAt + "（"
                    + (gapReason == null ? "缺少已收盘 K 线" : gapReason) + "），不判定结果。";
            case NO_SIGNAL -> "没有确认的方向计划。";
            case REJECTED -> "原观察被拒绝或数据不可用。";
            case UNVERIFIED -> "原始 61 根 4H 输入待核验，不计入有效结果。";
        };
    }

    private static Plan plan(SourceObservation observation) {
        return "LONG".equals(observation.direction()) ? observation.longPlan() : observation.shortPlan();
    }

    private record Rebuild(String digest, String status, String reason) { }

    private static Rebuild rebuild(SourceObservation observation, TreeMap<Long, IndexedBar> byOpen, long cutoff) {
        if (!WorkbenchStructureCalculator.VERSION.equals(observation.zoneVersion())) {
            return new Rebuild(null, "UNAVAILABLE",
                    "区域版本 " + observation.zoneVersion() + " 与当前重建版本不一致");
        }
        List<Bar> bars = new ArrayList<>();
        for (int index = 0; index < INPUT_BARS; index++) {
            long open = cutoff - (INPUT_BARS - index) * BAR_MS;
            IndexedBar slot = byOpen.get(open);
            if (slot == null) {
                return new Rebuild(null, "UNAVAILABLE", "缺少 " + Instant.ofEpochMilli(open) + " K 线");
            }
            if (!slot.valid()) {
                return new Rebuild(null, "UNAVAILABLE",
                        Instant.ofEpochMilli(open) + " " + slot.problem());
            }
            bars.add(slot.bar());
        }
        try {
            List<Candle> candles = bars.stream().map(Bar::candle).toList();
            WorkbenchStructureCalculator.Calculation calculation =
                    WorkbenchStructureCalculator.calculate(observation.instId(), candles,
                            observation.dataCutoffAt());
            if (calculation.analysis() == null) {
                return new Rebuild(null, "UNAVAILABLE",
                        calculation.rejectionReason() == null ? "区域计算失败" : calculation.rejectionReason());
            }
            WorkbenchStructureCalculator.Analysis analysis = calculation.analysis();
            Instant expectedStart = observation.dataCutoffAt().minusMillis(INPUT_BARS * BAR_MS);
            if (analysis.inputBars() != INPUT_BARS || !expectedStart.equals(analysis.inputStartAt())
                    || !observation.dataCutoffAt().equals(analysis.dataCutoffAt())) {
                return new Rebuild(null, "UNAVAILABLE", "重建窗口边界与原截止时点不一致");
            }
            String digest = analysis.inputDigest();
            if (observation.inputDigest() == null || observation.inputDigest().isBlank()) {
                return new Rebuild(digest, "UNVERIFIED", "原观察缺少 61 根输入摘要");
            }
            return new Rebuild(digest, digest.equalsIgnoreCase(observation.inputDigest())
                    ? "MATCHED" : "MISMATCH", digest.equalsIgnoreCase(observation.inputDigest())
                    ? null : "重建摘要与原观察摘要不一致");
        } catch (RuntimeException exception) {
            return new Rebuild(null, "UNAVAILABLE", "重建过程异常");
        }
    }

    private record IndexedCandles(TreeMap<Long, IndexedBar> bars, Long latestDeclaredOpen) { }

    private record IndexedBar(Bar bar, String problem) {
        boolean valid() {
            return bar != null && problem == null;
        }
    }

    private static IndexedCandles index(List<Candle> candles) {
        TreeMap<Long, IndexedBar> result = new TreeMap<>();
        Long latestDeclaredOpen = null;
        if (candles == null) return new IndexedCandles(result, null);
        for (Candle candle : candles) {
            if (candle == null || !Boolean.TRUE.equals(candle.confirmed())) continue;
            long open;
            try {
                open = instant(candle.datetime()).toEpochMilli();
            } catch (RuntimeException exception) {
                continue;
            }
            if (Math.floorMod(open, BAR_MS) != 0) continue;
            if (latestDeclaredOpen == null || open > latestDeclaredOpen) latestDeclaredOpen = open;
            Bar parsed = Bar.parse(candle, open);
            IndexedBar previous = result.get(open);
            if (parsed == null) {
                result.put(open, new IndexedBar(null, "K 线价格或成交量为无效数值"));
            } else if (previous == null) {
                result.put(open, new IndexedBar(parsed, null));
            } else if (!previous.valid()) {
                // Keep the first invalid/conflict reason; a later valid row cannot hide bad data.
            } else if (!previous.bar().same(parsed)) {
                result.put(open, new IndexedBar(null, "同一开盘时间存在冲突重复 K 线"));
            } else {
                // Exact duplicate rows are harmless.
            }
        }
        return new IndexedCandles(result, latestDeclaredOpen);
    }

    private static Instant instant(String text) {
        try {
            return Instant.parse(text);
        } catch (RuntimeException first) {
            return OffsetDateTime.parse(text).toInstant();
        }
    }

    private static double price(BigDecimal value) {
        return value == null || value.signum() <= 0 ? Double.NaN : value.doubleValue();
    }

    private static double nonNegative(String value) {
        try {
            double parsed = Double.parseDouble(value);
            return Double.isFinite(parsed) && parsed >= 0 ? parsed : Double.NaN;
        } catch (RuntimeException exception) {
            return Double.NaN;
        }
    }

    private static boolean digestRequired(String status) {
        return "OPPORTUNITY".equals(status) || "NO_SIGNAL".equals(status);
    }

    private static String validDirection(String direction) {
        return "LONG".equals(direction) || "SHORT".equals(direction) ? direction : "NONE";
    }

    private static String number(double value) {
        if (!Double.isFinite(value)) return "—";
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }

    private record Bar(long open, double o, double high, double low, double close,
            double volume, double quoteVolume, Candle candle) {
        static Bar parse(Candle candle, long open) {
            double o = price(candle.open());
            double high = price(candle.high());
            double low = price(candle.low());
            double close = price(candle.close());
            double volume = nonNegative(candle.volume());
            double quoteVolume = nonNegative(candle.quoteVolume());
            if (!Double.isFinite(o) || !Double.isFinite(high) || !Double.isFinite(low)
                    || !Double.isFinite(close) || !Double.isFinite(volume) || !(volume > 0)
                    || !Double.isFinite(quoteVolume)
                    || low > Math.min(o, close) || high < Math.max(o, close)) {
                return null;
            }
            return new Bar(open, o, high, low, close, volume, quoteVolume, candle);
        }

        boolean same(Bar other) {
            return o == other.o && high == other.high && low == other.low && close == other.close
                    && volume == other.volume && quoteVolume == other.quoteVolume;
        }
    }
}
