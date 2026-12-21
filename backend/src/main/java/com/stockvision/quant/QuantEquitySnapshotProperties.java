package com.stockvision.quant;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("coinscope.equity-snapshots")
class QuantEquitySnapshotProperties {
    private boolean samplingEnabled;
    private boolean readEnabled;
    private boolean realSamplingEnabled;
    private int bucketSeconds = 300;
    private int maxQueryDays = 31;
    private int maxFlowPages = 50;
    private long flowScanBudgetMs = 22_000;
    private long initialDelayMs = 15_000;
    private long sampleDelayMs = 300_000;

    boolean samplingEnabledFor(OkxTradingEnvironment environment) {
        return samplingEnabled && (environment == OkxTradingEnvironment.DEMO || realSamplingEnabled);
    }

    public boolean isSamplingEnabled() {
        return samplingEnabled;
    }

    public void setSamplingEnabled(boolean samplingEnabled) {
        this.samplingEnabled = samplingEnabled;
    }

    public boolean isReadEnabled() {
        return readEnabled;
    }

    public void setReadEnabled(boolean readEnabled) {
        this.readEnabled = readEnabled;
    }

    public boolean isRealSamplingEnabled() {
        return realSamplingEnabled;
    }

    public void setRealSamplingEnabled(boolean realSamplingEnabled) {
        this.realSamplingEnabled = realSamplingEnabled;
    }

    public int getBucketSeconds() {
        return bucketSeconds;
    }

    public void setBucketSeconds(int bucketSeconds) {
        if (bucketSeconds < 60 || bucketSeconds > 3600 || bucketSeconds % 60 != 0) {
            throw new IllegalArgumentException("Equity snapshot bucketSeconds must be a whole minute between 60 and 3600.");
        }
        this.bucketSeconds = bucketSeconds;
    }

    public int getMaxQueryDays() {
        return maxQueryDays;
    }

    public void setMaxQueryDays(int maxQueryDays) {
        if (maxQueryDays < 1 || maxQueryDays > 366) {
            throw new IllegalArgumentException("Equity snapshot maxQueryDays must be between 1 and 366.");
        }
        this.maxQueryDays = maxQueryDays;
    }

    public int getMaxFlowPages() {
        return maxFlowPages;
    }

    public void setMaxFlowPages(int maxFlowPages) {
        if (maxFlowPages < 1 || maxFlowPages > 500) {
            throw new IllegalArgumentException("Equity snapshot maxFlowPages must be between 1 and 500.");
        }
        this.maxFlowPages = maxFlowPages;
    }

    public long getFlowScanBudgetMs() {
        return flowScanBudgetMs;
    }

    public void setFlowScanBudgetMs(long flowScanBudgetMs) {
        if (flowScanBudgetMs < 1_000 || flowScanBudgetMs > 120_000) {
            throw new IllegalArgumentException("Equity snapshot flowScanBudgetMs must be between 1000 and 120000.");
        }
        this.flowScanBudgetMs = flowScanBudgetMs;
    }

    public long getInitialDelayMs() {
        return initialDelayMs;
    }

    public void setInitialDelayMs(long initialDelayMs) {
        if (initialDelayMs < 0) throw new IllegalArgumentException("Equity snapshot initialDelayMs must not be negative.");
        this.initialDelayMs = initialDelayMs;
    }

    public long getSampleDelayMs() {
        return sampleDelayMs;
    }

    public void setSampleDelayMs(long sampleDelayMs) {
        if (sampleDelayMs < 1_000) throw new IllegalArgumentException("Equity snapshot sampleDelayMs must be at least 1000.");
        this.sampleDelayMs = sampleDelayMs;
    }
}
