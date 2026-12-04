package com.stockvision.quant;

import java.util.Set;
import java.util.regex.Pattern;

/** Accepted identifier shape only. Public OKX data and instrument metadata establish availability. */
public final class QuantInstruments {
    private static final Pattern SPOT = Pattern.compile("[A-Z0-9]{1,20}-USDT");
    private static final Pattern SWAP = Pattern.compile("[A-Z0-9]{1,20}-USDT-SWAP");
    private static final Set<String> REMOVED_ASSETS = Set.of("SOL", "XRP");

    private QuantInstruments() { }

    static boolean spot(String value) { return valid(value, SPOT); }
    public static boolean swap(String value) { return valid(value, SWAP); }
    private static boolean valid(String value, Pattern pattern) {
        return value != null && pattern.matcher(value).matches()
                && !REMOVED_ASSETS.contains(value.substring(0, value.indexOf('-')));
    }
}
