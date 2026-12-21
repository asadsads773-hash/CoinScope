package com.stockvision.research;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/** The four approved market-state research instruments. */
public final class ResearchMarkets {
    public static final String BTC = "BTC-USDT-SWAP";
    public static final String XAU = "XAU-USDT-SWAP";
    public static final String QQQ = "QQQ-USDT-SWAP";
    public static final String SPY = "SPY-USDT-SWAP";
    public static final String BAR = "4H";
    public static final List<String> ALL = List.of(BTC, XAU, QQQ, SPY);
    public static final Map<String, String> CODES = Map.of(BTC, "BTC", XAU, "XAU", QQQ, "QQQ", SPY, "SPY");

    private ResearchMarkets() { }

    public static String normalize(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    public static boolean supported(String value) {
        return ALL.contains(normalize(value));
    }

    public static String code(String value) {
        return CODES.getOrDefault(normalize(value), "");
    }
}
