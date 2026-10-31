package com.stockvision.crypto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.util.List;

/** Conditional observation levels from closed 4H candles; never an order or a guaranteed forecast. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record FourHourTradePlan(String timeframe, String status, String reason, BigDecimal referencePrice,
        String candleCloseTime, String validUntil, BigDecimal atr14, BigDecimal support, BigDecimal resistance,
        String preferredDirection, List<Setup> setups) {
    public FourHourTradePlan { setups = List.copyOf(setups); }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Setup(String id, String direction, String type, String label, String status,
            BigDecimal entryLow, BigDecimal entryHigh, BigDecimal stopLoss, BigDecimal target1,
            BigDecimal target2, BigDecimal rewardRisk, String trigger, String invalidation) { }
}
