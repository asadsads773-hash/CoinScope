package com.stockvision.crypto;

import java.math.BigDecimal;

public record Candle(
        String datetime,
        BigDecimal open,
        BigDecimal high,
        BigDecimal low,
        BigDecimal close,
        String volume,
        String quoteVolume,
        Boolean confirmed) {
}
