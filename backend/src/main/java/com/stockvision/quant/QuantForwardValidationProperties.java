package com.stockvision.quant;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("coinscope.forward-validation")
class QuantForwardValidationProperties {
    private boolean readEnabled;
    private boolean freezeEnabled;
    private boolean samplingEnabled;
    private int maxObservations = 100;
    private int initialDelayMs = 60_000;
    private int sampleDelayMs = 300_000;
    private int samplePageSize = 20;
    private int maxDuePages = 100;
    private int maxFillPages = 50;
    private int fillScanBudgetMs = 22_000;

    public boolean isReadEnabled() {
        return readEnabled;
    }

    public void setReadEnabled(boolean readEnabled) {
        this.readEnabled = readEnabled;
    }

    public boolean isFreezeEnabled() {
        return freezeEnabled;
    }

    public void setFreezeEnabled(boolean freezeEnabled) {
        this.freezeEnabled = freezeEnabled;
    }

    public boolean isSamplingEnabled() {
        return samplingEnabled;
    }

    public void setSamplingEnabled(boolean samplingEnabled) {
        this.samplingEnabled = samplingEnabled;
    }

    public int getMaxObservations() {
        return maxObservations;
    }

    public void setMaxObservations(int maxObservations) {
        if (maxObservations < 1 || maxObservations > 1000) {
            throw new IllegalArgumentException("Forward validation maxObservations must be between 1 and 1000.");
        }
        this.maxObservations = maxObservations;
    }

    public int getInitialDelayMs() {
        return initialDelayMs;
    }

    public void setInitialDelayMs(int initialDelayMs) {
        if (initialDelayMs < 1_000) {
            throw new IllegalArgumentException("Forward validation initialDelayMs must be at least 1000.");
        }
        this.initialDelayMs = initialDelayMs;
    }

    public int getSampleDelayMs() {
        return sampleDelayMs;
    }

    public void setSampleDelayMs(int sampleDelayMs) {
        if (sampleDelayMs < 1_000) {
            throw new IllegalArgumentException("Forward validation sampleDelayMs must be at least 1000.");
        }
        this.sampleDelayMs = sampleDelayMs;
    }

    public int getSamplePageSize() {
        return samplePageSize;
    }

    public void setSamplePageSize(int samplePageSize) {
        if (samplePageSize < 1 || samplePageSize > 500) {
            throw new IllegalArgumentException("Forward validation samplePageSize must be between 1 and 500.");
        }
        this.samplePageSize = samplePageSize;
    }

    public int getMaxDuePages() {
        return maxDuePages;
    }

    public void setMaxDuePages(int maxDuePages) {
        if (maxDuePages < 1 || maxDuePages > 1000) {
            throw new IllegalArgumentException("Forward validation maxDuePages must be between 1 and 1000.");
        }
        this.maxDuePages = maxDuePages;
    }

    public int getMaxFillPages() {
        return maxFillPages;
    }

    public void setMaxFillPages(int maxFillPages) {
        if (maxFillPages < 1 || maxFillPages > 500) {
            throw new IllegalArgumentException("Forward validation maxFillPages must be between 1 and 500.");
        }
        this.maxFillPages = maxFillPages;
    }

    public int getFillScanBudgetMs() {
        return fillScanBudgetMs;
    }

    public void setFillScanBudgetMs(int fillScanBudgetMs) {
        if (fillScanBudgetMs < 1_000 || fillScanBudgetMs > 120_000) {
            throw new IllegalArgumentException(
                    "Forward validation fillScanBudgetMs must be between 1000 and 120000.");
        }
        this.fillScanBudgetMs = fillScanBudgetMs;
    }
}
