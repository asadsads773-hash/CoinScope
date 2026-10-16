package com.stockvision.crypto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.util.List;

/** A rules-based outlook computed only from candles already closed at the requested cutoff. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record CandleOutlook(String instId, String timeframe, String status, String bias, String label,
        String summary, String maSummary, TechnicalOutlook.Indicators indicators, BigDecimal price,
        String priceTime, String candleCloseTime, int barCount, String updatedAt, String warning,
        String source, String asOf, String dataStartTime, String candleOpenTime, List<Candle> candles) { }
