package com.stockvision.crypto;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import static com.stockvision.crypto.TechnicalOutlook.Indicators;

/** SMA 50/120, Wilder RSI 14, SMA-seeded EMA MACD 12/26/9, and BB 20 with population deviation. */
final class TechnicalOutlookCalculator {
    private TechnicalOutlookCalculator() { }

    static Indicators indicators(List<Candle> ascending) {
        double[] values = ascending.stream().mapToDouble(value -> value.close().doubleValue()).toArray();
        BigDecimal ma50 = mean(values, 50), ma120 = mean(values, 120), middle = mean(values, 20);
        BigDecimal upper = null, lower = null;
        if (middle != null) {
            double average = middle.doubleValue(), variance = 0;
            for (int i = values.length - 20; i < values.length; i++) variance += Math.pow(values[i] - average, 2);
            double spread = 2 * Math.sqrt(variance / 20);
            upper = decimal(average + spread); lower = decimal(average - spread);
        }
        BigDecimal rsi = null;
        if (values.length >= 15) {
            double gain = 0, loss = 0;
            for (int i = 1; i <= 14; i++) {
                double change = values[i] - values[i - 1]; gain += Math.max(0, change); loss += Math.max(0, -change);
            }
            gain /= 14; loss /= 14;
            for (int i = 15; i < values.length; i++) {
                double change = values[i] - values[i - 1];
                gain = (gain * 13 + Math.max(0, change)) / 14;
                loss = (loss * 13 + Math.max(0, -change)) / 14;
            }
            rsi = decimal(gain == 0 && loss == 0 ? 50 : loss == 0 ? 100 : 100 - 100 / (1 + gain / loss));
        }
        BigDecimal dif = null, dea = null, histogram = null;
        if (values.length >= 26) {
            double noise = Math.ulp(java.util.Arrays.stream(values).map(Math::abs).max().orElse(0)) * 64;
            double[] fast = ema(values, 12), slow = ema(values, 26);
            double[] differences = new double[values.length - 25];
            for (int i = 25; i < values.length; i++) differences[i - 25] = cleanNoise(fast[i] - slow[i], noise);
            dif = decimal(differences[differences.length - 1]);
            if (differences.length >= 9) {
                double[] signal = ema(differences, 9);
                dea = decimal(cleanNoise(signal[signal.length - 1], noise));
                // Chinese MACD convention: two times (DIF - DEA).
                histogram = decimal(cleanNoise(2 * (differences[differences.length - 1] - signal[signal.length - 1]), noise));
            }
        }
        return new Indicators(ma50, ma120, rsi, dif, dea, histogram, upper, middle, lower);
    }

    static Interpretation interpret(Indicators indicators, BigDecimal price, int count, boolean quality) {
        String ma = quality ? maSummary(indicators, price) : "日线数据不完整或过期，暂不展示均线结论。";
        if (price == null || !quality || count < 120) {
            String summary = price == null ? "最新价格暂不可用，等待行情恢复后自动分析。"
                    : !quality ? "日线数据存在缺口或尚未更新，暂不输出方向判断。"
                    : "已取得 " + count + " 根已收盘日线，MA120 至少需要 120 根；现有指标仅供观察，暂不输出完整方向判断。";
            return new Interpretation("INSUFFICIENT_DATA", "NEUTRAL", "数据不足", summary, ma);
        }
        int score = compare(price, indicators.ma50()) + compare(price, indicators.ma120())
                + compare(indicators.macdHistogram(), BigDecimal.ZERO)
                + (indicators.rsi14().compareTo(BigDecimal.valueOf(55)) > 0 ? 1
                        : indicators.rsi14().compareTo(BigDecimal.valueOf(45)) < 0 ? -1 : 0)
                + compare(price, indicators.bbMiddle());
        String bias = score >= 3 ? "BULLISH" : score <= -3 ? "BEARISH" : "NEUTRAL";
        String label = score >= 3 ? "看涨" : score <= -3 ? "看跌" : "中性震荡";
        var sentences = new ArrayList<String>();
        sentences.add("价格 " + number(price) + " 位于 MA50=" + number(indicators.ma50()) + " "
                + position(price, indicators.ma50()) + "、MA120=" + number(indicators.ma120()) + " "
                + position(price, indicators.ma120()) + "。");
        sentences.add("MACD DIF=" + number(indicators.macdDif()) + "、DEA=" + number(indicators.macdDea())
                + "，" + (indicators.macdHistogram().signum() > 0 ? "DIF 高于 DEA，动能偏强。"
                        : indicators.macdHistogram().signum() < 0 ? "DIF 低于 DEA，动能偏弱。" : "两线接近，动能持平。"));
        sentences.add("RSI14=" + number(indicators.rsi14()) + " 处于"
                + (indicators.rsi14().compareTo(BigDecimal.valueOf(55)) > 0 ? "偏强" : indicators.rsi14().compareTo(BigDecimal.valueOf(45)) < 0 ? "偏弱" : "中性")
                + "区域，价格位于 BB 中轨=" + number(indicators.bbMiddle()) + " " + position(price, indicators.bbMiddle()) + "。");
        sentences.add("综合日线指标，" + ("BULLISH".equals(bias) ? "当前技术面偏多。" : "BEARISH".equals(bias) ? "当前技术面偏空。" : "信号分歧，暂无明确方向，偏向区间震荡。"));
        return new Interpretation("READY", bias, label, String.join("", sentences), ma);
    }

    private static String maSummary(Indicators indicators, BigDecimal price) {
        if (price == null) return "最新价格暂不可用，无法比较均线位置。";
        if (indicators.ma120() == null) return indicators.ma50() == null ? "历史日线不足 50 根，暂无法计算 MA50 和 MA120。"
                : "价格 " + number(price) + " 位于 MA50=" + number(indicators.ma50()) + " " + position(price, indicators.ma50()) + "；历史日线不足 120 根，MA120 暂不可用。";
        int fast = price.compareTo(indicators.ma50()), slow = price.compareTo(indicators.ma120());
        String context = fast > 0 && slow > 0 ? "两条均线均位于价格下方，可作为回调时的支撑参考。"
                : fast < 0 && slow < 0 ? "两条均线均位于价格上方，可作为反弹时的阻力参考。"
                : "价格处于两条均线之间或附近，均线结构尚未形成一致方向；上方均线是阻力参考，下方均线是支撑参考。";
        return "价格 " + number(price) + " 位于 MA50=" + number(indicators.ma50()) + " " + position(price, indicators.ma50())
                + "、MA120=" + number(indicators.ma120()) + " " + position(price, indicators.ma120()) + "。" + context;
    }

    private static int compare(BigDecimal a, BigDecimal b) { return a == null || b == null ? 0 : Integer.signum(a.compareTo(b)); }
    private static String position(BigDecimal value, BigDecimal reference) {
        return value.compareTo(reference) > 0 ? "之上" : value.compareTo(reference) < 0 ? "之下" : "附近";
    }
    private static String number(BigDecimal value) { return value.round(new MathContext(8, RoundingMode.HALF_UP)).stripTrailingZeros().toPlainString(); }
    private static BigDecimal mean(double[] values, int window) {
        if (values.length < window) return null;
        double total = 0; for (int i = values.length - window; i < values.length; i++) total += values[i];
        return decimal(total / window);
    }
    private static double[] ema(double[] values, int window) {
        double[] result = new double[values.length];
        double total = 0; for (int i = 0; i < window; i++) total += values[i];
        result[window - 1] = total / window;
        double alpha = 2.0 / (window + 1);
        for (int i = window; i < values.length; i++) result[i] = alpha * values[i] + (1 - alpha) * result[i - 1];
        return result;
    }
    private static BigDecimal decimal(double value) { return BigDecimal.valueOf(value).round(new MathContext(14, RoundingMode.HALF_UP)).stripTrailingZeros(); }
    private static double cleanNoise(double value, double noise) { return Math.abs(value) <= noise ? 0 : value; }
    record Interpretation(String status, String bias, String label, String summary, String maSummary) { }
}
