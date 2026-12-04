package com.stockvision.jin10;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** 金十（交易侠 7201 网关）单品种实时报价。价格由网关的 1e6 定点整数还原。 */
public record Jin10Quote(
        String code,
        String datetime,
        long ts,
        BigDecimal last,
        BigDecimal bid,
        BigDecimal ask,
        BigDecimal open,
        BigDecimal high,
        BigDecimal low,
        BigDecimal prevClose,
        BigDecimal change,
        BigDecimal changePercent,
        long volume) {
}
