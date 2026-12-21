package com.stockvision.quant;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("coinscope.research-jobs")
class QuantResearchJobProperties {
    private boolean enabled;
    private boolean scheduleEnabled;
    private boolean backtestEnabled;
    private long initialDelayMs = 3_000;
    private long workerDelayMs = 2_000;
    private long leaseMs = 120_000;
    private int maxAttempts = 2;

    boolean isEnabled() {
        return enabled;
    }

    void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    boolean isScheduleEnabled() {
        return scheduleEnabled;
    }

    void setScheduleEnabled(boolean scheduleEnabled) {
        this.scheduleEnabled = scheduleEnabled;
    }

    boolean isBacktestEnabled() {
        return backtestEnabled;
    }

    void setBacktestEnabled(boolean backtestEnabled) {
        this.backtestEnabled = backtestEnabled;
    }

    long getInitialDelayMs() {
        return initialDelayMs;
    }

    void setInitialDelayMs(long initialDelayMs) {
        if (initialDelayMs < 0) throw new IllegalArgumentException("Research job initial delay must not be negative.");
        this.initialDelayMs = initialDelayMs;
    }

    long getWorkerDelayMs() {
        return workerDelayMs;
    }

    void setWorkerDelayMs(long workerDelayMs) {
        if (workerDelayMs < 100) throw new IllegalArgumentException("Research job worker delay must be at least 100 ms.");
        this.workerDelayMs = workerDelayMs;
    }

    long getLeaseMs() {
        return leaseMs;
    }

    void setLeaseMs(long leaseMs) {
        if (leaseMs < 1_000 || leaseMs > 3_600_000) {
            throw new IllegalArgumentException("Research job lease must be between 1000 and 3600000 ms.");
        }
        this.leaseMs = leaseMs;
    }

    int getMaxAttempts() {
        return maxAttempts;
    }

    void setMaxAttempts(int maxAttempts) {
        if (maxAttempts < 1 || maxAttempts > 10) {
            throw new IllegalArgumentException("Research job maxAttempts must be between 1 and 10.");
        }
        this.maxAttempts = maxAttempts;
    }
}
