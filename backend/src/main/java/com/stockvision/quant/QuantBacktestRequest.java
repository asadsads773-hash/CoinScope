package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Validated JSON surface: built-in CTA templates and public spot symbols. */
record QuantBacktestRequest(String templateId, String instId, String bar, int bars, ObjectNode payload) {
    static final String BTC_DRIFT = "btc-drift-15m";
    private static final Set<String> FIELDS = Set.of("templateId", "instId", "bar", "bars", "capital", "rate",
            "slippage", "size", "priceTick", "parameters");
    private static final Map<String, Long> INTERVALS = Map.of("15m", 900_000L,
            "1H", 3_600_000L, "4H", 14_400_000L);
    // Keep aligned with quant/runner.py SPECS and the pinned upstream strategy defaults.
    private static final Map<String, Parameter> DOUBLE_MA = Map.of(
            "fast_window", new Parameter("10", "2", "98", true),
            "slow_window", new Parameter("20", "3", "99", true));
    private static final Map<String, Parameter> EMA_CROSS = Map.of(
            "fast_window", new Parameter("20", "2", "119", true),
            "slow_window", new Parameter("60", "3", "120", true));
    private static final Map<String, Parameter> TREND_PULLBACK = Map.of(
            "fast_window", new Parameter("20", "2", "98", true),
            "slow_window", new Parameter("60", "3", "99", true),
            "atr_window", new Parameter("14", "2", "50", true),
            "trail_atr", new Parameter("3", "1", "8", false));
    private static final Map<String, Parameter> RSI_TREND_PULLBACK = Map.of(
            "ema_window", new Parameter("96", "2", "150", true),
            "rsi_window", new Parameter("10", "2", "50", true),
            "lower_rsi", new Parameter("38", "1", "49", true),
            "exit_rsi", new Parameter("66", "51", "99", true));
    private static final Map<String, Parameter> KELTNER_BREAKOUT = Map.of(
            "ema_window", new Parameter("72", "2", "150", true),
            "atr_window", new Parameter("14", "2", "100", true),
            "band_atr", new Parameter("2.3", "0.1", "10", false));
    private static final Map<String, Parameter> DONCHIAN_ONE = Map.of(
            "entry_window", new Parameter("60", "3", "150", true),
            "exit_window", new Parameter("24", "2", "149", true));
    private static final Map<String, Parameter> BOLL_CHANNEL = Map.of(
            "boll_window", new Parameter("18", "2", "99", true),
            "boll_dev", new Parameter("3.4", "0.1", "10", false),
            "cci_window", new Parameter("10", "2", "99", true),
            "atr_window", new Parameter("30", "2", "99", true),
            "sl_multiplier", new Parameter("5.2", "0.1", "20", false),
            "fixed_size", new Parameter("1", "0.000001", "100", false));
    private static final Parameter FIXED_SIZE = new Parameter("1", "0.000001", "100", false);
    private static final Parameter TRAILING_PERCENT = new Parameter("0.8", "0.01", "50", false);
    private static final Map<String, Parameter> ATR_RSI = Map.of(
            "atr_length", new Parameter("22", "2", "98", true),
            "atr_ma_length", new Parameter("10", "1", "98", true),
            "rsi_length", new Parameter("5", "2", "99", true),
            "rsi_entry", new Parameter("16", "0", "49", true),
            "trailing_percent", TRAILING_PERCENT, "fixed_size", FIXED_SIZE);
    private static final Map<String, Parameter> DUAL_THRUST = Map.of(
            "k1", new Parameter("0.4", "0.01", "5", false),
            "k2", new Parameter("0.6", "0.01", "5", false), "fixed_size", FIXED_SIZE);
    private static final Map<String, Parameter> TEST_STRATEGY = Map.of(
            "test_trigger", new Parameter("10", "1", "50", true));
    private static final Map<String, Parameter> TURTLE_SIGNAL = Map.of(
            "entry_window", new Parameter("20", "2", "99", true),
            "exit_window", new Parameter("10", "2", "99", true),
            "atr_window", new Parameter("20", "2", "99", true),
            "fixed_size", new Parameter("1", "1", "100", true));
    private static final Set<String> CUSTOM_TEMPLATES = Set.of("adx-regime", "tsmom", "zscore-reversion", "supertrend", "squeeze");
    private static final Map<String, Parameter> VOLATILITY_TARGET = Map.of(
            "fixed_size", FIXED_SIZE,
            "target_volatility", new Parameter("20", "0", "200", false),
            "volatility_window", new Parameter("20", "2", "100", true),
            "max_position", new Parameter("1", "0.000001", "100", false));
    private static final Parameter MOMENTUM_WINDOW = new Parameter("20", "2", "100", true);
    private static final Parameter MOMENTUM_THRESHOLD = new Parameter("0", "0", "20", false);
    private static final Parameter ZSCORE_WINDOW = new Parameter("20", "2", "100", true);
    private static final Parameter ENTRY_Z = new Parameter("2", "0.1", "10", false);
    private static final Parameter EXIT_Z = new Parameter("0.5", "0", "5", false);
    private static final Map<String, Parameter> ADX_REGIME = custom(Map.of(
            "adx_window", new Parameter("14", "2", "40", true),
            "adx_lower", new Parameter("20", "0", "100", false),
            "adx_upper", new Parameter("25", "0", "100", false),
            "momentum_window", MOMENTUM_WINDOW, "momentum_threshold", MOMENTUM_THRESHOLD,
            "zscore_window", ZSCORE_WINDOW, "entry_z", ENTRY_Z, "exit_z", EXIT_Z));
    private static final Map<String, Parameter> TSMOM = custom(Map.of(
            "momentum_window", MOMENTUM_WINDOW, "momentum_threshold", MOMENTUM_THRESHOLD));
    private static final Map<String, Parameter> ZSCORE_REVERSION = custom(Map.of(
            "zscore_window", ZSCORE_WINDOW, "entry_z", ENTRY_Z, "exit_z", EXIT_Z));
    private static final Map<String, Parameter> SUPERTREND = custom(Map.of(
            "atr_window", new Parameter("10", "2", "100", true),
            "atr_multiplier", new Parameter("3", "0.1", "10", false)));
    private static final Map<String, Parameter> SQUEEZE = custom(Map.of(
            "squeeze_window", new Parameter("20", "2", "50", true),
            "atr_window", new Parameter("20", "2", "100", true),
            "boll_dev", new Parameter("2", "0.1", "10", false),
            "kc_multiplier", new Parameter("1.5", "0.1", "10", false)));
    private static final Map<String, Integer> ALL_BARS = Map.of("15m", 300, "1H", 300, "4H", 300);
    private static final Map<String, Parameter> DRIFT = Map.of(
            "trend_window", new Parameter("96", "48", "192", true),
            "stop_atr", new Parameter("2.75", "1", "5", false),
            "reward_ratio", new Parameter("5", "1", "10", false),
            "hold_bars", new Parameter("192", "16", "384", true));
    private static final Map<String, TemplateSpec> TEMPLATES = Map.ofEntries(
            Map.entry(BTC_DRIFT, new TemplateSpec(DRIFT, Map.of("15m", 480))),
            Map.entry("double-ma", new TemplateSpec(DOUBLE_MA, ALL_BARS)),
            Map.entry("ema-cross", new TemplateSpec(EMA_CROSS, ALL_BARS)),
            Map.entry("trend-pullback", new TemplateSpec(TREND_PULLBACK, Map.of("4H", 300))),
            Map.entry("rsi-trend-pullback", new TemplateSpec(RSI_TREND_PULLBACK, Map.of("4H", 300))),
            Map.entry("keltner-breakout", new TemplateSpec(KELTNER_BREAKOUT, Map.of("4H", 300))),
            Map.entry("donchian-one", new TemplateSpec(DONCHIAN_ONE, Map.of("4H", 300))),
            Map.entry("boll-channel", new TemplateSpec(BOLL_CHANNEL, Map.of("15m", 300, "4H", 300))),
            Map.entry("atr-rsi", new TemplateSpec(ATR_RSI, ALL_BARS)),
            Map.entry("dual-thrust", new TemplateSpec(DUAL_THRUST, Map.of("15m", 400, "1H", 300, "4H", 300))),
            Map.entry("test-strategy", new TemplateSpec(TEST_STRATEGY, ALL_BARS)),
            Map.entry("turtle-signal", new TemplateSpec(TURTLE_SIGNAL, ALL_BARS)),
            Map.entry("adx-regime", new TemplateSpec(ADX_REGIME, ALL_BARS)),
            Map.entry("tsmom", new TemplateSpec(TSMOM, ALL_BARS)),
            Map.entry("zscore-reversion", new TemplateSpec(ZSCORE_REVERSION, ALL_BARS)),
            Map.entry("supertrend", new TemplateSpec(SUPERTREND, ALL_BARS)),
            Map.entry("squeeze", new TemplateSpec(SQUEEZE, ALL_BARS)));

    long intervalMillis() { return intervalMillis(bar); }
    static Long intervalMillis(String bar) { return bar == null ? null : INTERVALS.get(bar); }

    static boolean supports(String templateId, String bar) {
        TemplateSpec template = templateId == null ? null : TEMPLATES.get(templateId);
        return template != null && bar != null && template.minimumBars().containsKey(bar);
    }
    static boolean customTemplate(String templateId) { return CUSTOM_TEMPLATES.contains(templateId); }
    static boolean paperOnly(String templateId) {
        return Set.of("test-strategy", "trend-pullback", "rsi-trend-pullback", "keltner-breakout", "donchian-one", BTC_DRIFT).contains(templateId);
    }

    private static Map<String, Parameter> custom(Map<String, Parameter> strategy) {
        Map<String, Parameter> parameters = new LinkedHashMap<>(VOLATILITY_TARGET);
        parameters.putAll(strategy);
        return Map.copyOf(parameters);
    }

    static int minimumBars(String templateId, String bar) {
        return TEMPLATES.get(templateId).minimumBars().get(bar);
    }

    /** Keep aligned with quant/runner.py warmup_count; no market access required. */
    static int warmupBars(String templateId, String bar) {
        if (customTemplate(templateId)) return 120;
        return switch (templateId) {
            case BTC_DRIFT -> 384;
            case "test-strategy" -> 0;
            case "ema-cross", "rsi-trend-pullback", "keltner-breakout", "donchian-one" -> 200;
            case "trend-pullback" -> 120;
            case "dual-thrust" -> "15m".equals(bar) ? 192 : 100;
            default -> 100;
        };
    }

    static QuantBacktestRequest parse(JsonNode input, ObjectMapper mapper) {
        return parse(input, mapper, new BigDecimal("10000"));
    }

    static QuantBacktestRequest parse(JsonNode input, ObjectMapper mapper, BigDecimal minCapital) {
        if (input == null || !input.isObject()) throw invalid("回测请求必须是 JSON 对象。");
        input.fieldNames().forEachRemaining(name -> {
            if (!FIELDS.contains(name)) throw invalid("不支持的回测字段：" + name + "。");
        });
        String template = text(input, "templateId", null);
        TemplateSpec spec = TEMPLATES.get(template);
        if (spec == null) throw invalid("请选择已接入的 CTA 策略模板。");
        String symbol = text(input, "instId", null);
        if (!QuantInstruments.spot(symbol)) {
            throw invalid("回测需要有效的 OKX USDT 现货品种，且有连续已收盘行情。");
        }
        if (BTC_DRIFT.equals(template) && !"BTC-USDT".equals(symbol)) throw invalid("此策略仅提供 BTC 行情。");
        String bar = text(input, "bar", "15m");
        if (!INTERVALS.containsKey(bar)) throw invalid("周期仅支持 15m、1H、4H。");
        Integer minimumBars = spec.minimumBars().get(bar);
        if (minimumBars == null) throw invalid("所选模板不支持 " + bar + " 行情周期，请选择模板提供的周期。");
        JsonNode count = input.get("bars");
        if (count != null && (!count.isIntegralNumber() || !count.canConvertToInt())) {
            throw invalid("K 线数量必须是整数。");
        }
        int bars = count == null ? Math.max(1000, minimumBars) : count.intValue();
        if (bars < 300 || bars > 3000) throw invalid("K 线数量必须在 300 至 3000 之间。");
        if (bars < minimumBars) throw invalid("所选模板的 " + bar + " 回测至少需要 " + minimumBars + " 根 K 线用于预热。");
        var payload = mapper.createObjectNode().put("templateId", template).put("instId", symbol)
                .put("bar", bar).put("bars", bars);
        number(input, payload, "capital", "100000",
                minCapital.stripTrailingZeros().toPlainString(), "100000000");
        number(input, payload, "rate", "0.001", "0", "0.01");
        number(input, payload, "slippage", "0", "0", "100000");
        number(input, payload, "size", "1", "0.000001", "100");
        number(input, payload, "priceTick", "0.01", "0.00000001", "10000");
        JsonNode parameters = input.get("parameters");
        if (parameters != null && (!parameters.isObject() || parameters.size() > 16)) {
            throw invalid("策略参数必须是最多 16 个字段的 JSON 对象。");
        }
        payload.set("parameters", validateParameters(template, parameters == null ? mapper.createObjectNode() : parameters, mapper));
        return new QuantBacktestRequest(template, symbol, bar, bars, payload);
    }

    private static ObjectNode validateParameters(String template, JsonNode input, ObjectMapper mapper) {
        Map<String, Parameter> spec = TEMPLATES.get(template).parameters();
        input.fieldNames().forEachRemaining(key -> {
            if (!spec.containsKey(key)) throw invalid("策略参数包含未知字段：" + key + "。");
        });
        ObjectNode result = mapper.createObjectNode();
        spec.forEach((key, rule) -> {
            number(input, result, key, rule.fallback(), rule.min(), rule.max());
            if (rule.integer() && result.path(key).decimalValue().stripTrailingZeros().scale() > 0) {
                throw invalid(key + " 必须是整数。");
            }
        });
        if (Set.of("double-ma", "ema-cross", "trend-pullback").contains(template)
                && result.path("fast_window").decimalValue()
                .compareTo(result.path("slow_window").decimalValue()) >= 0) {
            throw invalid("快均线周期必须小于慢均线周期。");
        }
        if (template.equals("atr-rsi") && result.path("atr_length").decimalValue()
                .add(result.path("atr_ma_length").decimalValue()).compareTo(new BigDecimal("100")) > 0) {
            throw invalid("ATR 周期与 ATR 均线周期之和不能超过 100。");
        }
        if (Set.of("adx-regime", "zscore-reversion").contains(template)
                && result.path("exit_z").decimalValue().compareTo(result.path("entry_z").decimalValue()) >= 0) {
            throw invalid("退出 Z 值必须小于入场 Z 值。");
        }
        if (template.equals("adx-regime")
                && result.path("adx_lower").decimalValue().compareTo(result.path("adx_upper").decimalValue()) >= 0) {
            throw invalid("ADX 震荡阈值必须小于趋势阈值。");
        }
        if (template.equals("donchian-one")
                && result.path("exit_window").asInt() >= result.path("entry_window").asInt()) {
            throw invalid("离场通道周期必须小于入场通道周期。");
        }
        return result;
    }

    private static String text(JsonNode input, String field, String fallback) {
        JsonNode node = input.get(field);
        if (node == null && fallback != null) return fallback;
        if (node == null || !node.isTextual() || node.asText().isBlank()) throw invalid("缺少或无效的 " + field + "。");
        return node.asText();
    }

    private static void number(JsonNode input, ObjectNode output, String field, String fallback,
            String min, String max) {
        JsonNode node = input.get(field);
        if (node != null && !node.isNumber()) throw invalid(field + " 必须是数值。");
        BigDecimal value;
        try { value = node == null ? new BigDecimal(fallback) : node.decimalValue(); }
        catch (RuntimeException exception) { throw invalid(field + " 必须是有限数值。"); }
        if (value.compareTo(new BigDecimal(min)) < 0 || value.compareTo(new BigDecimal(max)) > 0) {
            throw invalid(field + " 必须在 " + min + " 至 " + max + " 之间。");
        }
        output.put(field, value);
    }

    private static ResponseStatusException invalid(String detail) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail);
    }

    private record Parameter(String fallback, String min, String max, boolean integer) { }
    private record TemplateSpec(Map<String, Parameter> parameters, Map<String, Integer> minimumBars) { }
}
