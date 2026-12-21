package com.stockvision.quant;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("coinscope.strategy-lifecycle")
class QuantStrategyLifecycleProperties {
    private boolean enabled = true;
    private int previewTtlSeconds = 300;
    private int maxBudgetRenewalDays = 366;
    private int maxVersions = 500;
    private int evidenceTtlSeconds = 30 * 86_400;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getPreviewTtlSeconds() {
        return previewTtlSeconds;
    }

    public void setPreviewTtlSeconds(int previewTtlSeconds) {
        if (previewTtlSeconds < 15 || previewTtlSeconds > 3_600) {
            throw new IllegalArgumentException(
                    "Strategy lifecycle previewTtlSeconds must be between 15 and 3600.");
        }
        this.previewTtlSeconds = previewTtlSeconds;
    }

    public int getMaxBudgetRenewalDays() {
        return maxBudgetRenewalDays;
    }

    public void setMaxBudgetRenewalDays(int maxBudgetRenewalDays) {
        if (maxBudgetRenewalDays < 1 || maxBudgetRenewalDays > 3_660) {
            throw new IllegalArgumentException(
                    "Strategy lifecycle maxBudgetRenewalDays must be between 1 and 3660.");
        }
        this.maxBudgetRenewalDays = maxBudgetRenewalDays;
    }

    public int getMaxVersions() {
        return maxVersions;
    }

    public void setMaxVersions(int maxVersions) {
        if (maxVersions < 1 || maxVersions > 10_000) {
            throw new IllegalArgumentException(
                    "Strategy lifecycle maxVersions must be between 1 and 10000.");
        }
        this.maxVersions = maxVersions;
    }

    public int getEvidenceTtlSeconds() {
        return evidenceTtlSeconds;
    }

    public void setEvidenceTtlSeconds(int evidenceTtlSeconds) {
        if (evidenceTtlSeconds < 60 || evidenceTtlSeconds > 365 * 86_400) {
            throw new IllegalArgumentException(
                    "Strategy lifecycle evidenceTtlSeconds must be between 60 and 31536000.");
        }
        this.evidenceTtlSeconds = evidenceTtlSeconds;
    }
}
