package com.stockvision.crypto;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "crypto_instrument")
public class CryptoInstrument {
    @Id
    @Column(length = 32, nullable = false)
    private String instId;

    @Column(length = 16, nullable = false)
    private String baseCcy;

    @Column(length = 16, nullable = false)
    private String quoteCcy;

    @Column(length = 12, nullable = false)
    private String instType;

    protected CryptoInstrument() {
    }

    public CryptoInstrument(String instId, String baseCcy, String quoteCcy, String instType) {
        this.instId = instId;
        this.baseCcy = baseCcy;
        this.quoteCcy = quoteCcy;
        this.instType = instType;
    }

    public String getInstId() { return instId; }
    public String getBaseCcy() { return baseCcy; }
    public String getQuoteCcy() { return quoteCcy; }
    public String getInstType() { return instType; }
}
