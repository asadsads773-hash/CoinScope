package com.stockvision.crypto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;

/** Public, unexpired option-family OI and a named near-ATM IV reference. IV is a fraction. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record CryptoOptionsMetrics(String instId, String coinSymbol, String instFamily,
        BigDecimal totalContracts, BigDecimal totalCoinVolume, BigDecimal totalUsdValue,
        int totalInstrumentCount, String updatedAt, String source, String referenceExpiry,
        BigDecimal referenceStrike, BigDecimal underlyingPrice, OptionReference call,
        OptionReference put, String warning) {
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record OptionReference(String instId, BigDecimal markIv, BigDecimal bidIv, BigDecimal askIv,
            BigDecimal contracts, BigDecimal coinVolume, BigDecimal usdValue, String updatedAt) { }
}
