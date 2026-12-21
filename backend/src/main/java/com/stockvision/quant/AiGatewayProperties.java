package com.stockvision.quant;

import java.math.BigDecimal;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("coinscope.ai")
class AiGatewayProperties {
    private BigDecimal monthlyBudgetUsd = BigDecimal.ZERO;
    private BigDecimal dailyBudgetUsd = BigDecimal.ZERO;
    private BigDecimal maxCallCostUsd = new BigDecimal("0.25");
    private BigDecimal maxCallerCostUsd = new BigDecimal("0.25");
    private int cacheTtlSeconds = 300;
    private int maxInputBytes = 48000;
    private int timeoutMs = 12000;
    private int recoveryAfterMs = 300000;
    private int maxAuditRows = 100;
    private String gatewayToken = "";
    private String directRevision = "";

    public void setDirectRevision(String value) { directRevision=value==null?"":value.strip(); }
    public String getDirectRevision() { return directRevision; }
    boolean direct(String revision, String action) {
        return !directRevision.isEmpty() && directRevision.equals(revision)
                && ("TEST".equals(action) || "ANALYZE".equals(action));
    }

    public BigDecimal getMonthlyBudgetUsd() {
        return monthlyBudgetUsd;
    }

    public void setMonthlyBudgetUsd(BigDecimal monthlyBudgetUsd) {
        if (monthlyBudgetUsd == null || monthlyBudgetUsd.signum() < 0
                || monthlyBudgetUsd.compareTo(new BigDecimal("100000")) > 0) {
            throw new IllegalArgumentException("AI monthly budget must be between 0 and 100000 USD.");
        }
        this.monthlyBudgetUsd = monthlyBudgetUsd.setScale(8);
    }

    public BigDecimal getDailyBudgetUsd() {
        return dailyBudgetUsd;
    }

    public void setDailyBudgetUsd(BigDecimal dailyBudgetUsd) {
        if (dailyBudgetUsd == null || dailyBudgetUsd.signum() < 0
                || dailyBudgetUsd.compareTo(new BigDecimal("100000")) > 0) {
            throw new IllegalArgumentException("AI daily budget must be between 0 and 100000 USD.");
        }
        this.dailyBudgetUsd = dailyBudgetUsd.setScale(8);
    }

    public BigDecimal getMaxCallCostUsd() {
        return maxCallCostUsd;
    }

    public void setMaxCallCostUsd(BigDecimal maxCallCostUsd) {
        if (maxCallCostUsd == null || maxCallCostUsd.signum() <= 0
                || maxCallCostUsd.compareTo(new BigDecimal("1000")) > 0) {
            throw new IllegalArgumentException("AI max call cost must be greater than 0 and no more than 1000 USD.");
        }
        this.maxCallCostUsd = maxCallCostUsd.setScale(8);
    }

    public BigDecimal getMaxCallerCostUsd() {
        return maxCallerCostUsd;
    }

    public void setMaxCallerCostUsd(BigDecimal maxCallerCostUsd) {
        if (maxCallerCostUsd == null || maxCallerCostUsd.signum() <= 0
                || maxCallerCostUsd.compareTo(new BigDecimal("1000")) > 0) {
            throw new IllegalArgumentException("AI caller call limit must be greater than 0 and no more than 1000 USD.");
        }
        this.maxCallerCostUsd = maxCallerCostUsd.setScale(8);
    }

    public int getCacheTtlSeconds() {
        return cacheTtlSeconds;
    }

    public void setCacheTtlSeconds(int cacheTtlSeconds) {
        if (cacheTtlSeconds < 0 || cacheTtlSeconds > 86400) {
            throw new IllegalArgumentException("AI cache TTL must be between 0 and 86400 seconds.");
        }
        this.cacheTtlSeconds = cacheTtlSeconds;
    }

    public int getMaxInputBytes() {
        return maxInputBytes;
    }

    public void setMaxInputBytes(int maxInputBytes) {
        if (maxInputBytes < 1024 || maxInputBytes > 48000) {
            throw new IllegalArgumentException("AI max input bytes must be between 1024 and 48000.");
        }
        this.maxInputBytes = maxInputBytes;
    }

    public int getTimeoutMs() {
        return timeoutMs;
    }

    public void setTimeoutMs(int timeoutMs) {
        if (timeoutMs < 1000 || timeoutMs > 60000) {
            throw new IllegalArgumentException("AI timeout must be between 1000 and 60000 milliseconds.");
        }
        this.timeoutMs = timeoutMs;
    }

    public int getRecoveryAfterMs() {
        return recoveryAfterMs;
    }

    public void setRecoveryAfterMs(int recoveryAfterMs) {
        if (recoveryAfterMs < 30000 || recoveryAfterMs > 86400000) {
            throw new IllegalArgumentException("AI recovery threshold must be between 30 seconds and 24 hours.");
        }
        this.recoveryAfterMs = recoveryAfterMs;
    }

    public int getMaxAuditRows() {
        return maxAuditRows;
    }

    public void setMaxAuditRows(int maxAuditRows) {
        if (maxAuditRows < 1 || maxAuditRows > 200) {
            throw new IllegalArgumentException("AI max audit rows must be between 1 and 200.");
        }
        this.maxAuditRows = maxAuditRows;
    }

    public String getGatewayToken() {
        return gatewayToken;
    }

    public void setGatewayToken(String gatewayToken) {
        if (gatewayToken == null || gatewayToken.length() > 256
                || (!gatewayToken.isEmpty() && gatewayToken.length() < 16)) {
            throw new IllegalArgumentException("AI gateway token is invalid.");
        }
        this.gatewayToken = gatewayToken;
    }
}
