package com.stockvision.quant;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("coinscope.strategy-competition")
class QuantStrategyCompetitionProperties {
    private boolean enabled;
    private long leaseMs = 120_000;

    boolean isEnabled() {
        return enabled;
    }

    void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    long getLeaseMs() {
        return leaseMs;
    }

    void setLeaseMs(long leaseMs) {
        if (leaseMs < 1_000 || leaseMs > 3_600_000) {
            throw new IllegalArgumentException("Strategy competition lease must be between 1000 and 3600000 ms.");
        }
        this.leaseMs = leaseMs;
    }
}
