package com.stockvision.crypto;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Instant;
import java.util.List;

/** Prior 20-bar high/low and Wilder ATR14; all inputs must be closed, contiguous historical 4H candles. */
final class FourHourTradePlanCalculator {
    private static final long INTERVAL_MILLIS = 14_400_000L;
    private static final MathContext MC = MathContext.DECIMAL128;
    private static final MathContext DISPLAY = new MathContext(10);
    private static final BigDecimal FOURTEEN = new BigDecimal("14"), THIRTEEN = new BigDecimal("13");
    private static final BigDecimal ZONE = new BigDecimal("0.35"), BUFFER = new BigDecimal("0.75");
    private static final BigDecimal BREAK = new BigDecimal("0.10"), CHASE = new BigDecimal("0.50");
    private static final BigDecimal TWO = new BigDecimal("2");
    private static final String RULES = "基于已收盘4小时K线及前20根支撑阻力，ATR14使用Wilder平滑。"
            + "回踩区宽0.35ATR、止损缓冲0.75ATR；突破确认缓冲0.10ATR、最多追价0.50ATR、止损缓冲0.50ATR。"
            + "目标按最不利入场端的1R/2R推导，并非预测必达价；下一根4小时K线收盘时重算。";

    private FourHourTradePlanCalculator() { }

    static FourHourTradePlan calculate(String timeframe, String outlookStatus, boolean quality, List<Candle> candles) {
        if (!"4H".equals(timeframe)) return null;
        if (!"READY".equals(outlookStatus) || !quality || candles == null || candles.size() < 21) {
            return unavailable("4小时研判尚未就绪或历史数据不连续，暂不提供多空点位。", candles);
        }
        if (!valid(candles)) return unavailable("4小时K线存在未收盘、时间缺口或无效价格，暂不提供多空点位。", candles);
        Candle signal = candles.getLast();
        BigDecimal support = null, resistance = null;
        for (int index = candles.size() - 21; index < candles.size() - 1; index++) {
            Candle value = candles.get(index);
            support = support == null ? value.low() : support.min(value.low());
            resistance = resistance == null ? value.high() : resistance.max(value.high());
        }
        BigDecimal atr = atr14(candles);
        if (atr.signum() <= 0 || support.compareTo(resistance) >= 0) {
            return unavailable("4小时价格缺少有效波动或支撑阻力区间，暂不生成多空点位。", candles);
        }
        String closeTime = Instant.parse(signal.datetime()).plusMillis(INTERVAL_MILLIS).toString();
        List<FourHourTradePlan.Setup> setups = List.of(
                setup("SUPPORT_PULLBACK_LONG", "LONG", "PULLBACK", "支撑回踩多", support,
                        support.add(atr.multiply(ZONE)), support.subtract(atr.multiply(BUFFER)), signal),
                setup("RESISTANCE_PULLBACK_SHORT", "SHORT", "PULLBACK", "阻力反弹空",
                        resistance.subtract(atr.multiply(ZONE)), resistance,
                        resistance.add(atr.multiply(BUFFER)), signal),
                setup("RESISTANCE_BREAKOUT_LONG", "LONG", "BREAKOUT", "突破阻力多",
                        resistance.add(atr.multiply(BREAK)), resistance.add(atr.multiply(CHASE)),
                        resistance.subtract(atr.multiply(CHASE)), signal),
                setup("SUPPORT_BREAKOUT_SHORT", "SHORT", "BREAKOUT", "跌破支撑空",
                        support.subtract(atr.multiply(CHASE)), support.subtract(atr.multiply(BREAK)),
                        support.add(atr.multiply(CHASE)), signal));
        if (setups.stream().noneMatch(value -> value.entryLow() != null)) {
            return unavailable("4小时价格无法构成有效的入场、止损和目标关系，暂不提供点位。", candles);
        }
        boolean confirmedLong = setups.stream().anyMatch(value -> "LONG".equals(value.direction()) && "CONFIRMED".equals(value.status()));
        boolean confirmedShort = setups.stream().anyMatch(value -> "SHORT".equals(value.direction()) && "CONFIRMED".equals(value.status()));
        String preferred = confirmedLong == confirmedShort ? "WAIT" : confirmedLong ? "LONG" : "SHORT";
        return new FourHourTradePlan("4H", "READY", RULES, signal.close(), closeTime,
                Instant.parse(closeTime).plusMillis(INTERVAL_MILLIS).toString(), clean(atr), support, resistance, preferred, setups);
    }

    private static FourHourTradePlan.Setup setup(String id, String direction, String type, String label,
            BigDecimal low, BigDecimal high, BigDecimal stop, Candle signal) {
        boolean isLong = "LONG".equals(direction), pullback = "PULLBACK".equals(type);
        BigDecimal entry = isLong ? high : low;
        BigDecimal risk = isLong ? entry.subtract(stop) : stop.subtract(entry);
        BigDecimal target1 = isLong ? entry.add(risk) : entry.subtract(risk);
        BigDecimal target2 = isLong ? entry.add(risk.multiply(TWO)) : entry.subtract(risk.multiply(TWO));
        if (low.signum() <= 0 || low.compareTo(high) >= 0 || stop.signum() <= 0 || risk.signum() <= 0
                || target1.signum() <= 0 || target2.signum() <= 0
                || (isLong ? stop.compareTo(low) >= 0 : stop.compareTo(high) <= 0)) {
            return new FourHourTradePlan.Setup(id, direction, type, label, "BLOCKED", null, null, null, null, null, null,
                    "价格或风险距离无效，暂不提供该场景点位。", "等待下一根4小时K线收盘后重新计算。");
        }
        String zone = "[" + number(low) + ", " + number(high) + "]";
        String trigger = pullback
                ? "已收盘4小时K线触及入场区" + zone + "，" + (isLong ? "阳线收回" : "阴线回落") + "且收盘仍在区间内才确认。"
                : "已收盘4小时K线" + (isLong ? "向上突破" : "向下跌破") + "前20根边界及0.10ATR缓冲，收盘落在入场区" + zone + "才确认。";
        boolean inZone = signal.close().compareTo(low) >= 0 && signal.close().compareTo(high) <= 0;
        boolean touchesZone = signal.low().compareTo(high) <= 0 && signal.high().compareTo(low) >= 0;
        boolean reversal = isLong ? signal.close().compareTo(signal.open()) > 0 : signal.close().compareTo(signal.open()) < 0;
        boolean triggered = pullback ? touchesZone && reversal : isLong
                ? signal.close().compareTo(low) >= 0 : signal.close().compareTo(high) <= 0;
        // A breakout has not started while price remains on the pre-break side of its future stop.
        boolean invalidated = pullback && (isLong ? signal.close().compareTo(stop) <= 0 : signal.close().compareTo(stop) >= 0);
        // Triggers are evaluated at the close; earlier candle extremes are not post-entry stop events.
        boolean chase = triggered && (isLong ? signal.close().compareTo(high) > 0 : signal.close().compareTo(low) < 0);
        String status = invalidated || chase ? "BLOCKED" : triggered && inZone ? "CONFIRMED" : "WAITING";
        String invalidation = (isLong ? "价格触及或跌破止损 " : "价格触及或升破止损 ") + number(stop)
                + " 时场景失效；" + (isLong ? "收盘高于入场上沿" : "收盘低于入场下沿")
                + "时不追价；下一根4小时K线收盘重算。"
                + (invalidated ? " 本根收盘已触及失效条件。" : chase ? " 本根收盘已超出追价范围。" : "");
        return new FourHourTradePlan.Setup(id, direction, type, label, status, clean(low), clean(high), clean(stop),
                clean(target1), clean(target2), TWO, trigger, invalidation);
    }

    private static boolean valid(List<Candle> candles) {
        long previous = Long.MIN_VALUE;
        try {
            for (Candle value : candles) {
                if (value == null || !Boolean.TRUE.equals(value.confirmed()) || value.open() == null || value.high() == null
                        || value.low() == null || value.close() == null || value.low().signum() <= 0
                        || value.low().compareTo(value.open().min(value.close())) > 0
                        || value.high().compareTo(value.open().max(value.close())) < 0) return false;
                long at = Instant.parse(value.datetime()).toEpochMilli();
                if (Math.floorMod(at, INTERVAL_MILLIS) != 0
                        || previous != Long.MIN_VALUE && at - previous != INTERVAL_MILLIS) return false;
                previous = at;
            }
            return true;
        } catch (RuntimeException exception) { return false; }
    }

    private static BigDecimal atr14(List<Candle> candles) {
        BigDecimal atr = BigDecimal.ZERO;
        for (int index = 1; index < candles.size(); index++) {
            Candle current = candles.get(index);
            BigDecimal priorClose = candles.get(index - 1).close();
            BigDecimal range = current.high().subtract(current.low(), MC)
                    .max(current.high().subtract(priorClose, MC).abs())
                    .max(current.low().subtract(priorClose, MC).abs());
            if (index <= 14) atr = atr.add(range, MC);
            else atr = atr.multiply(THIRTEEN, MC).add(range, MC).divide(FOURTEEN, MC);
            if (index == 14) atr = atr.divide(FOURTEEN, MC);
        }
        return atr;
    }

    private static FourHourTradePlan unavailable(String reason, List<Candle> candles) {
        BigDecimal price = null;
        String closeTime = null, validUntil = null;
        if (candles != null && !candles.isEmpty() && candles.getLast() != null && valid(List.of(candles.getLast()))) {
            Candle last = candles.getLast();
            price = last.close();
            closeTime = Instant.parse(last.datetime()).plusMillis(INTERVAL_MILLIS).toString();
            validUntil = Instant.parse(closeTime).plusMillis(INTERVAL_MILLIS).toString();
        }
        return new FourHourTradePlan("4H", "UNAVAILABLE", reason, price, closeTime, validUntil, null, null, null, "WAIT", List.of());
    }
    private static BigDecimal clean(BigDecimal value) { return value.stripTrailingZeros(); }
    private static String number(BigDecimal value) { return clean(value.round(DISPLAY)).toPlainString(); }
}
