package com.stockvision.quant;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("coinscope.capital-efficiency")
class QuantCapitalEfficiencyProperties {
    private boolean readEnabled;
    private int maxGapSeconds = 600;
    private int maxDataLagSeconds = 1800;
    private int maxQueryDays = 31;

    public boolean isReadEnabled() {
        return readEnabled;
    }

    public void setReadEnabled(boolean readEnabled) {
        this.readEnabled = readEnabled;
    }

    public int getMaxGapSeconds() {
        return maxGapSeconds;
    }

    public void setMaxGapSeconds(int maxGapSeconds) {
        if (maxGapSeconds < 60 || maxGapSeconds > 86_400) {
            throw new IllegalArgumentException(
                    "Capital efficiency maxGapSeconds must be between 60 and 86400.");
        }
        this.maxGapSeconds = maxGapSeconds;
    }

    public int getMaxQueryDays() {
        return maxQueryDays;
    }

    public void setMaxQueryDays(int maxQueryDays) {
        if (maxQueryDays < 1 || maxQueryDays > 366) {
            throw new IllegalArgumentException(
                    "Capital efficiency maxQueryDays must be between 1 and 366.");
        }
        this.maxQueryDays = maxQueryDays;
    }

    public int getMaxDataLagSeconds() {
        return maxDataLagSeconds;
    }

    public void setMaxDataLagSeconds(int maxDataLagSeconds) {
        if (maxDataLagSeconds < 60 || maxDataLagSeconds > 86_400) {
            throw new IllegalArgumentException(
                    "Capital efficiency maxDataLagSeconds must be between 60 and 86400.");
        }
        this.maxDataLagSeconds = maxDataLagSeconds;
    }
}
