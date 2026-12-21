package com.stockvision.crypto;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;

final class WorkbenchStructureCalculator {
    static final String VERSION = "zones-v1";
    static final long FOUR_HOURS = 14_400_000L;
    private static final int WARMUP = 61;
    private static final double ZONE_FACTOR = 0.175;

    record Zone(double center, double lower, double upper, int count) { }

    record Plan(String direction, double trigger, double invalid, double target, boolean confirmed,
            String triggerCondition, String invalidationCondition) { }

    record Analysis(Instant dataCutoffAt, Instant signalOpenAt, Instant inputStartAt, int inputBars,
            double atr, Zone baseSupport, Zone baseResistance, Zone support, Zone resistance,
            int baseSide, int zoneSide, List<Plan> plans, String inputDigest) {
        Analysis {
            plans = List.copyOf(plans);
        }
    }

    record Calculation(Analysis analysis, String rejectionReason, boolean retryable) {
        static Calculation accepted(Analysis analysis) {
            return new Calculation(analysis, null, false);
        }

        static Calculation rejected(String reason, boolean retryable) {
            return new Calculation(null, reason, retryable);
        }
    }

    private WorkbenchStructureCalculator() { }

    static Calculation calculate(String instId, List<Candle> rows, Instant closedAt) {
        if (instId == null || rows == null || closedAt == null
                || Math.floorMod(closedAt.toEpochMilli(), FOUR_HOURS) != 0) {
            return Calculation.rejected("4H 收盘截止时间或输入数据无效。", false);
        }
        long cutoff = closedAt.toEpochMilli();
        long windowStart = cutoff - FOUR_HOURS * WARMUP;
        long signalTime = cutoff - FOUR_HOURS;
        TreeMap<Long, Bar> byTime = new TreeMap<>();
        for (Candle candle : rows) {
            if (candle == null || !Boolean.TRUE.equals(candle.confirmed())) continue;
            long time;
            try {
                time = Instant.parse(candle.datetime()).toEpochMilli();
            } catch (RuntimeException exception) {
                continue;
            }
            if (time + FOUR_HOURS > cutoff || time < windowStart) continue;
            if (Math.floorMod(time, FOUR_HOURS) != 0) {
                return Calculation.rejected("4H K 线时间未对齐。", false);
            }
            Bar bar = Bar.parse(candle, time);
            if (bar == null) return Calculation.rejected("4H K 线价格或成交量无效。", false);
            Bar previous = byTime.putIfAbsent(bar.time, bar);
            if (previous != null && !previous.same(bar)) {
                return Calculation.rejected("4H K 线存在冲突的重复记录。", false);
            }
        }
        if (byTime.size() != WARMUP || byTime.firstKey() != windowStart
                || byTime.lastKey() != signalTime) {
            return Calculation.rejected("连续已收盘 4H K 线不足 61 根，等待补齐。", true);
        }
        List<Bar> bars = List.copyOf(byTime.values());

        Bar signal = bars.getLast();
        List<Bar> prior = bars.subList(0, WARMUP - 1);
        double atr = wilder(prior);
        if (!(atr > 0) || !Double.isFinite(atr)) {
            return Calculation.rejected("4H 波动范围无效，未生成区域。", false);
        }
        List<Bar> recent = prior.subList(prior.size() - 20, prior.size());
        double supportCenter = recent.stream().mapToDouble(Bar::low).min().orElseThrow();
        double resistanceCenter = recent.stream().mapToDouble(Bar::high).max().orElseThrow();
        double base = prior.getLast().close;
        Zone baseSupport = zone(new Cluster(supportCenter, 0), atr);
        Zone baseResistance = zone(new Cluster(resistanceCenter, 0), atr);
        Cluster supportCluster = cluster(prior, 1, atr, base);
        Cluster resistanceCluster = cluster(prior, -1, atr, base);
        Zone support = supportCluster == null ? null : zone(supportCluster, atr);
        Zone resistance = resistanceCluster == null ? null : zone(resistanceCluster, atr);
        int baseSide = evaluate(baseSupport, baseResistance, signal);
        int zoneSide = evaluate(support, resistance, signal);

        double width = ZONE_FACTOR * atr;
        if (support == null || resistance == null || support.center() <= width
                || support.center() + width >= resistance.center() - width) {
            return Calculation.rejected("支撑与阻力区域缺失、重叠或价格宽度无效，未生成计划。", false);
        }
        double longTrigger = support.center() + width;
        double longInvalid = support.center() - width;
        double longTarget = resistance.center() - width;
        double shortTrigger = resistance.center() - width;
        double shortInvalid = resistance.center() + width;
        double shortTarget = support.center() + width;
        boolean inRange = signal.close > longTrigger && signal.close < longTarget;
        List<Plan> plans = List.of(
                new Plan("LONG", longTrigger, longInvalid, longTarget, zoneSide == 1 && inRange,
                        "已收盘 4H K 线回踩支撑上沿并收回，且收盘位于支撑上沿与阻力下沿之间。",
                        "收盘跌破支撑下沿 " + number(longInvalid) + " 时失效；下一根已收盘 4H K 线重算。"),
                new Plan("SHORT", shortTrigger, shortInvalid, shortTarget, zoneSide == -1 && inRange,
                        "已收盘 4H K 线上探阻力下沿并跌回，且收盘位于支撑上沿与阻力下沿之间。",
                        "收盘升破阻力上沿 " + number(shortInvalid) + " 时失效；下一根已收盘 4H K 线重算。"));
        Analysis analysis = new Analysis(closedAt, Instant.ofEpochMilli(signal.time),
                Instant.ofEpochMilli(windowStart), bars.size(), atr, baseSupport, baseResistance,
                support, resistance, baseSide, zoneSide, plans, digest(instId, closedAt, bars));
        return Calculation.accepted(analysis);
    }

    private static double wilder(List<Bar> bars) {
        double atr = 0;
        for (int index = 1; index < bars.size(); index++) {
            Bar current = bars.get(index);
            double previous = bars.get(index - 1).close;
            double range = Math.max(current.high, previous) - Math.min(current.low, previous);
            if (index <= 14) atr += range;
            else atr = (atr * 13 + range) / 14;
            if (index == 14) atr /= 14;
        }
        return atr;
    }

    private static Cluster cluster(List<Bar> prior, int side, double atr, double anchor) {
        List<Point> points = new ArrayList<>();
        for (int index = 2; index < prior.size() - 2; index++) {
            double price = side == 1 ? prior.get(index).low : prior.get(index).high;
            if ((anchor - price) * side < 0) continue;
            boolean pivot = true;
            for (int offset : new int[]{-2, -1, 1, 2}) {
                double neighbour = side == 1 ? prior.get(index + offset).low : prior.get(index + offset).high;
                if (side * (neighbour - price) <= 0) {
                    pivot = false;
                    break;
                }
            }
            if (pivot) points.add(new Point(price, index, prior.get(index).volume));
        }
        double meanVolume = prior.stream().mapToDouble(Bar::volume).average().orElseThrow();
        Cluster best = null;
        for (Point point : points) {
            List<Point> group = points.stream()
                    .filter(item -> Math.abs(item.price - point.price) <= 0.35 * atr).toList();
            if (group.size() < 2) continue;
            double center = group.stream().mapToDouble(Point::price).average().orElseThrow();
            double score = group.stream().mapToDouble(item -> Math.min(2, item.volume / meanVolume)
                    * (1 + (double) item.index / prior.size())).sum()
                    / (1 + Math.abs(center - anchor) / atr);
            if (best == null || score > best.score) best = new Cluster(center, group.size(), score);
        }
        return best;
    }

    private static Zone zone(Cluster point, double atr) {
        if (point == null) return null;
        double offset = ZONE_FACTOR * atr;
        return new Zone(point.center, point.center - offset, point.center + offset, point.count);
    }

    private static int evaluate(Zone support, Zone resistance, Bar signal) {
        if (support != null && resistance != null && support.upper >= resistance.lower) return 0;
        boolean longSignal = support != null && signal.low <= support.upper
                && signal.close > support.upper && signal.close > signal.open;
        boolean shortSignal = resistance != null && signal.high >= resistance.lower
                && signal.close < resistance.lower && signal.close < signal.open;
        return longSignal ? 1 : shortSignal ? -1 : 0;
    }

    private static String digest(String instId, Instant closedAt, List<Bar> bars) {
        StringBuilder canonical = new StringBuilder(VERSION).append('\n').append(instId).append('\n')
                .append(closedAt).append('\n');
        for (Bar bar : bars) {
            canonical.append(bar.time).append('|')
                    .append(number(bar.open)).append('|').append(number(bar.high)).append('|')
                    .append(number(bar.low)).append('|').append(number(bar.close)).append('|')
                    .append(number(bar.volume)).append('\n');
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String number(double value) {
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }

    private record Point(double price, int index, double volume) { }

    private record Cluster(double center, int count, double score) {
        Cluster(double center, int count) {
            this(center, count, 0);
        }
    }

    private record Bar(long time, double open, double high, double low, double close, double volume) {
        static Bar parse(Candle candle, long time) {
            double open = Decimal.positive(candle.open());
            double high = Decimal.positive(candle.high());
            double low = Decimal.positive(candle.low());
            double close = Decimal.positive(candle.close());
            double volume = Decimal.positive(candle.volume());
            if (!Arrays.stream(new double[]{open, high, low, close, volume}).allMatch(Double::isFinite)
                    || low > Math.min(open, close) || high < Math.max(open, close)) return null;
            return new Bar(time, open, high, low, close, volume);
        }

        boolean same(Bar other) {
            return time == other.time && open == other.open && high == other.high && low == other.low
                    && close == other.close && volume == other.volume;
        }
    }

    private static final class Decimal {
        private Decimal() { }

        static double positive(BigDecimal value) {
            return value == null || value.signum() <= 0 ? Double.NaN : value.doubleValue();
        }

        static double positive(String value) {
            try {
                return positive(new BigDecimal(value));
            } catch (RuntimeException exception) {
                return Double.NaN;
            }
        }
    }
}
