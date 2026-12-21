package com.stockvision.quant;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("coinscope.factor-tasks")
class QuantFactorTaskProperties {
    private boolean enabled;
    private boolean scheduleEnabled;
    private long initialDelayMs = 15_000;
    private long scanDelayMs = 5_000;
    private long leaseMs = 30_000;
    private int maxAttempts = 2;
    private int maxHypotheses = 24;
    private long maxDurationMs = 15_000;
    private String defaultBar = "4H";
    private int defaultBars = 300;
    private int defaultHorizon = 6;
    private String defaultInstruments = "BTC-USDT-SWAP,ETH-USDT-SWAP";

    boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    boolean isScheduleEnabled() {
        return scheduleEnabled;
    }

    public void setScheduleEnabled(boolean scheduleEnabled) {
        this.scheduleEnabled = scheduleEnabled;
    }

    long getInitialDelayMs() {
        return initialDelayMs;
    }

    public void setInitialDelayMs(long initialDelayMs) {
        if (initialDelayMs < 0) throw new IllegalArgumentException("initialDelayMs must not be negative");
        this.initialDelayMs = initialDelayMs;
    }

    long getScanDelayMs() {
        return scanDelayMs;
    }

    public void setScanDelayMs(long scanDelayMs) {
        if (scanDelayMs < 100) throw new IllegalArgumentException("scanDelayMs must be at least 100");
        this.scanDelayMs = scanDelayMs;
    }

    long getLeaseMs() {
        return leaseMs;
    }

    public void setLeaseMs(long leaseMs) {
        if (leaseMs < 1_000 || leaseMs > 120_000) throw new IllegalArgumentException("leaseMs must be between 1000 and 120000");
        this.leaseMs = leaseMs;
    }

    int getMaxAttempts() {
        return maxAttempts;
    }

    public void setMaxAttempts(int maxAttempts) {
        if (maxAttempts < 1 || maxAttempts > 5) throw new IllegalArgumentException("maxAttempts must be between 1 and 5");
        this.maxAttempts = maxAttempts;
    }

    int getMaxHypotheses() {
        return maxHypotheses;
    }

    public void setMaxHypotheses(int maxHypotheses) {
        if (maxHypotheses < 1 || maxHypotheses > 24) throw new IllegalArgumentException("maxHypotheses must be between 1 and 24");
        this.maxHypotheses = maxHypotheses;
    }

    long getMaxDurationMs() {
        return maxDurationMs;
    }

    public void setMaxDurationMs(long maxDurationMs) {
        if (maxDurationMs < 100 || maxDurationMs > 15_000) {
            throw new IllegalArgumentException("maxDurationMs must be between 100 and 15000");
        }
        this.maxDurationMs = maxDurationMs;
    }

    String getDefaultBar() {
        return defaultBar;
    }

    public void setDefaultBar(String defaultBar) {
        this.defaultBar = defaultBar;
    }

    int getDefaultBars() {
        return defaultBars;
    }

    public void setDefaultBars(int defaultBars) {
        this.defaultBars = defaultBars;
    }

    int getDefaultHorizon() {
        return defaultHorizon;
    }

    public void setDefaultHorizon(int defaultHorizon) {
        this.defaultHorizon = defaultHorizon;
    }

    String getDefaultInstruments() {
        return defaultInstruments;
    }

    public void setDefaultInstruments(String defaultInstruments) {
        this.defaultInstruments = defaultInstruments;
    }
}
