package com.stockvision.crypto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;

/** Free-source metrics retain provider coverage and display precision. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AdvancedMarketMetrics(String instId, String coinSymbol, String updatedAt,
                                    Elr elr, GlobalLiquidations globalLiquidations) {
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Elr(String status, String canonicalStatus, String asset, BigDecimal value, String unit,
                      BigDecimal openInterestBtc, BigDecimal reserveBtc, String dataDate, String asOf, String buildAt,
                      String source, String sourceUrl, String scope, String venueCoverage, String reserveCoverage,
                      String observedAt, String sourceUpdatedAt, String warning, String reason) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record GlobalLiquidations(String status, String period, String unit,
                                     BigDecimal totalUsd, BigDecimal longUsd, BigDecimal shortUsd,
                                     boolean complete, boolean approximated, String source, String sourceUrl,
                                     String scope, String observedAt, String sourceUpdatedAt,
                                     String warning, String reason) { }
}
