package com.stockvision.quant;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("coinscope.fusion-experiment")
class QuantFusionExperimentProperties {
    private boolean enabled = true;
    private int maxRecords = 50;
    private long leaseMs = 180_000;

    boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    int getMaxRecords() {
        return maxRecords;
    }

    public void setMaxRecords(int maxRecords) {
        if (maxRecords < 1 || maxRecords > 100) {
            throw new IllegalArgumentException("Fusion maxRecords must be between 1 and 100.");
        }
        this.maxRecords = maxRecords;
    }

    long getLeaseMs() {
        return leaseMs;
    }

    public void setLeaseMs(long leaseMs) {
        if (leaseMs < 10_000 || leaseMs > 900_000) {
            throw new IllegalArgumentException("Fusion leaseMs must be between 10000 and 900000.");
        }
        this.leaseMs = leaseMs;
    }
}
