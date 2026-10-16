package com.stockvision.crypto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;

/** OKX public oi/oiCcy/oiUsd values; updatedAt is the exchange's data return time. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record CryptoOpenInterest(String instId, BigDecimal contracts, BigDecimal coinVolume,
                                 String coinSymbol, BigDecimal usdValue, String updatedAt, String source) { }
