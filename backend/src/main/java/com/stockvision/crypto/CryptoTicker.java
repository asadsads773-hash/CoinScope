package com.stockvision.crypto;

import java.math.BigDecimal;

public record CryptoTicker(
        String instId,
        String name,
        String baseCcy,
        String quoteCcy,
        String exchange,
        String datetime,
        BigDecimal last,
        BigDecimal open24h,
        BigDecimal change24h,
        BigDecimal changePercent24h,
        BigDecimal high24h,
        BigDecimal low24h,
        String volume24h,
        String volumeCcy24h,
        String turnover24h) {
}
