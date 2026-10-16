package com.stockvision.crypto;

import java.math.BigDecimal;

/** Closed daily indicators compared with a recent price; this is a rules summary, not a probability. */
public record TechnicalOutlook(String instId, String timeframe, String status, String bias, String label,
        String summary, String maSummary, Indicators indicators, BigDecimal price, String priceTime,
        String candleCloseTime, int barCount, String updatedAt, String warning, String source) {
    public record Indicators(BigDecimal ma50, BigDecimal ma120, BigDecimal rsi14, BigDecimal macdDif,
            BigDecimal macdDea, BigDecimal macdHistogram, BigDecimal bbUpper, BigDecimal bbMiddle,
            BigDecimal bbLower) { }
}
