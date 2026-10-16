package com.stockvision.crypto;

import java.math.BigDecimal;

/** Rates are ratios (0.0001 = 0.01%), not percentages or account fees. */
public record FundingRate(String instId, BigDecimal fundingRate, BigDecimal settlementRate,
        String settlementState, String fundingTime, String nextFundingTime, String datetime,
        boolean stale, String warning) { }
