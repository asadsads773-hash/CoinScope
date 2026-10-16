package com.stockvision.crypto;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.format.DateTimeFormatter;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

@Entity
@Table(name = "crypto_candle_history", indexes = {
        @Index(name = "idx_candle_pair_bar_time", columnList = "inst_id, bar, candle_time")
})
public class CryptoCandleHistory {
    @Id
    @Column(length = 80, nullable = false)
    private String id;

    @Column(name = "inst_id", length = 32, nullable = false)
    private String instId;

    @Column(length = 8, nullable = false)
    private String bar;

    @Column(name = "candle_time", nullable = false)
    private Instant candleTime;

    @Column(precision = 36, scale = 18, nullable = false)
    private BigDecimal open;

    @Column(precision = 36, scale = 18, nullable = false)
    private BigDecimal high;

    @Column(precision = 36, scale = 18, nullable = false)
    private BigDecimal low;

    @Column(precision = 36, scale = 18, nullable = false)
    private BigDecimal close;

    @Column(length = 64)
    private String volume;

    @Column(name = "quote_volume", length = 64)
    private String quoteVolume;

    @Column
    private Boolean confirmed;

    protected CryptoCandleHistory() {
    }

    public CryptoCandleHistory(String instId, String bar, Candle candle) {
        this.candleTime = Instant.parse(candle.datetime());
        this.id = instId + "|" + bar + "|" + candleTime.toEpochMilli();
        this.instId = instId;
        this.bar = bar;
        this.open = candle.open();
        this.high = candle.high();
        this.low = candle.low();
        this.close = candle.close();
        this.volume = candle.volume();
        this.quoteVolume = candle.quoteVolume();
        this.confirmed = candle.confirmed();
    }

    public Candle toCandle() {
        return new Candle(DateTimeFormatter.ISO_INSTANT.format(candleTime), open, high, low, close, volume, quoteVolume, confirmed);
    }

    public Instant getCandleTime() {
        return candleTime;
    }
}
