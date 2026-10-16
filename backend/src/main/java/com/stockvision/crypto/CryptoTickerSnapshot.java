package com.stockvision.crypto;

import java.math.BigDecimal;
import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "crypto_ticker_latest")
public class CryptoTickerSnapshot {
    @Id
    @Column(name = "inst_id", length = 32, nullable = false)
    private String instId;
    @Column(length = 64)
    private String name;
    @Column(name = "base_ccy", length = 16)
    private String baseCcy;
    @Column(name = "quote_ccy", length = 16)
    private String quoteCcy;
    @Column(length = 8)
    private String exchange;
    @Column(name = "ticker_time", nullable = false)
    private Instant tickerTime;
    @Column(precision = 36, scale = 18)
    private BigDecimal last;
    @Column(name = "open24h", precision = 36, scale = 18)
    private BigDecimal open24h;
    @Column(name = "change24h", precision = 36, scale = 18)
    private BigDecimal change24h;
    @Column(name = "change_percent24h", precision = 36, scale = 18)
    private BigDecimal changePercent24h;
    @Column(name = "high24h", precision = 36, scale = 18)
    private BigDecimal high24h;
    @Column(name = "low24h", precision = 36, scale = 18)
    private BigDecimal low24h;
    @Column(name = "volume24h", length = 64)
    private String volume24h;
    @Column(name = "volume_ccy24h", length = 64)
    private String volumeCcy24h;
    @Column(name = "turnover24h", length = 64)
    private String turnover24h;
    @Column(length = 16, nullable = false)
    private String source;
    @Column(name = "saved_at", nullable = false)
    private Instant savedAt;

    protected CryptoTickerSnapshot() { }
}
