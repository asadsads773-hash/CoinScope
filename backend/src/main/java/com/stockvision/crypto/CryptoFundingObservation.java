package com.stockvision.crypto;

import java.math.BigDecimal;
import java.time.Instant;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

@Entity
@Table(name = "crypto_funding_observation", indexes = {
        @Index(name = "idx_funding_pair_observed", columnList = "inst_id, observed_at")
})
public class CryptoFundingObservation {
    @Id @Column(length = 80) private String id;
    @Column(name = "inst_id", length = 32, nullable = false) private String instId;
    @Column(name = "observed_at", nullable = false) private Instant observedAt;
    @Column(name = "funding_rate", precision = 36, scale = 18) private BigDecimal fundingRate;
    @Column(name = "settlement_rate", precision = 36, scale = 18) private BigDecimal settlementRate;
    @Column(name = "settlement_state", length = 16) private String settlementState;
    @Column(name = "funding_time") private Instant fundingTime;
    @Column(name = "next_funding_time") private Instant nextFundingTime;

    protected CryptoFundingObservation() { }

    public CryptoFundingObservation(FundingRate rate) {
        instId = rate.instId();
        observedAt = Instant.parse(rate.datetime());
        id = instId + "|" + observedAt.toEpochMilli();
        fundingRate = rate.fundingRate();
        settlementRate = rate.settlementRate();
        settlementState = rate.settlementState();
        fundingTime = rate.fundingTime() == null ? null : Instant.parse(rate.fundingTime());
        nextFundingTime = rate.nextFundingTime() == null ? null : Instant.parse(rate.nextFundingTime());
    }

    public FundingRate toRate(boolean stale, String warning) {
        return new FundingRate(instId, fundingRate, settlementRate, settlementState,
                fundingTime == null ? null : fundingTime.toString(), nextFundingTime == null ? null : nextFundingTime.toString(),
                observedAt.toString(), stale, warning);
    }
}
