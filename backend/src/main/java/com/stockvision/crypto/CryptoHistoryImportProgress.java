package com.stockvision.crypto;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "crypto_history_import_progress")
public class CryptoHistoryImportProgress {
    @Id
    @Column(length = 48, nullable = false)
    private String id;

    @Column(name = "inst_id", length = 32, nullable = false)
    private String instId;

    @Column(length = 8, nullable = false)
    private String bar;

    @Column(name = "next_after", length = 20)
    private String nextAfter;

    @Column(nullable = false)
    private boolean complete;

    @Column(name = "pages_imported", nullable = false)
    private long pagesImported;

    @Column(name = "candles_imported", nullable = false)
    private long candlesImported;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected CryptoHistoryImportProgress() {
    }

    public CryptoHistoryImportProgress(String instId, String bar) {
        this.id = instId + "|" + bar;
        this.instId = instId;
        this.bar = bar;
        this.updatedAt = Instant.now();
    }

    public String getId() { return id; }
    public String getInstId() { return instId; }
    public String getBar() { return bar; }
    public String getNextAfter() { return nextAfter; }
    public boolean isComplete() { return complete; }
    public long getPagesImported() { return pagesImported; }
    public long getCandlesImported() { return candlesImported; }

    public void advance(String nextAfter, int candleCount, boolean complete) {
        this.nextAfter = nextAfter;
        this.pagesImported += 1;
        this.candlesImported += candleCount;
        this.complete = complete;
        this.updatedAt = Instant.now();
    }

    public void markComplete() {
        this.complete = true;
        this.updatedAt = Instant.now();
    }
}
