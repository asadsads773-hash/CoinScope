package com.stockvision.quant;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("coinscope.autonomous-research")
class AutonomousResearchProperties {
    private boolean enabled;
    private boolean scheduleEnabled;
    private int scheduleIntervalMinutes = 240;
    private long initialDelayMs = 60_000;
    private long pollDelayMs = 30_000;
    private long leaseTimeoutMs = 120_000;
    private long requestTimeoutMs = 15_000;
    private int maxResponseBytes = 131_072;
    private int maxAttempts = 2;
    private int maxContextItems = 8;
    private long taskDeadlineMs = 1_800_000;
    private long maxPollBackoffMs = 300_000;
    private double dailyBudgetUsd;
    private double maxCostPerRunUsd;
    private String proposalMode = "ai-gateway";
    private String proposalUrl = "";
    private String proposalToken = "";
    private String validatorUrl = "";
    private String validatorToken = "";
    private String contextUrl = "";
    private String contextToken = "";
    private String researchJobsUrl = "";
    private String researchJobsToken = "";

    boolean upstreamConfigured() {
        boolean proposal = "ai-gateway".equals(proposalMode) || configured(proposalUrl);
        return proposal && configured(validatorUrl) && configured(contextUrl)
                && configured(researchJobsUrl);
    }

    private static boolean configured(String value) {
        return value != null && !value.isBlank();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isScheduleEnabled() {
        return scheduleEnabled;
    }

    public void setScheduleEnabled(boolean scheduleEnabled) {
        this.scheduleEnabled = scheduleEnabled;
    }

    public int getScheduleIntervalMinutes() {
        return scheduleIntervalMinutes;
    }

    public void setScheduleIntervalMinutes(int scheduleIntervalMinutes) {
        this.scheduleIntervalMinutes = bounded(scheduleIntervalMinutes, 15, 1440, "scheduleIntervalMinutes");
    }

    public long getInitialDelayMs() {
        return initialDelayMs;
    }

    public void setInitialDelayMs(long initialDelayMs) {
        this.initialDelayMs = atLeast(initialDelayMs, 0, "initialDelayMs");
    }

    public long getPollDelayMs() {
        return pollDelayMs;
    }

    public void setPollDelayMs(long pollDelayMs) {
        this.pollDelayMs = atLeast(pollDelayMs, 1_000, "pollDelayMs");
    }

    public long getLeaseTimeoutMs() {
        return leaseTimeoutMs;
    }

    public void setLeaseTimeoutMs(long leaseTimeoutMs) {
        this.leaseTimeoutMs = atLeast(leaseTimeoutMs, 1_000, "leaseTimeoutMs");
    }

    public long getRequestTimeoutMs() {
        return requestTimeoutMs;
    }

    public void setRequestTimeoutMs(long requestTimeoutMs) {
        this.requestTimeoutMs = atLeast(requestTimeoutMs, 100, "requestTimeoutMs");
    }

    public int getMaxResponseBytes() {
        return maxResponseBytes;
    }

    public void setMaxResponseBytes(int maxResponseBytes) {
        this.maxResponseBytes = bounded(maxResponseBytes, 4_096, 1_048_576, "maxResponseBytes");
    }

    public int getMaxAttempts() {
        return maxAttempts;
    }

    public void setMaxAttempts(int maxAttempts) {
        this.maxAttempts = bounded(maxAttempts, 1, 10, "maxAttempts");
    }

    public int getMaxContextItems() {
        return maxContextItems;
    }

    public void setMaxContextItems(int maxContextItems) {
        this.maxContextItems = bounded(maxContextItems, 1, 32, "maxContextItems");
    }

    public long getTaskDeadlineMs() {
        return taskDeadlineMs;
    }

    public void setTaskDeadlineMs(long taskDeadlineMs) {
        this.taskDeadlineMs = atLeast(taskDeadlineMs, 1_000, "taskDeadlineMs");
    }

    public long getMaxPollBackoffMs() {
        return maxPollBackoffMs;
    }

    public void setMaxPollBackoffMs(long maxPollBackoffMs) {
        this.maxPollBackoffMs = atLeast(maxPollBackoffMs, 1_000, "maxPollBackoffMs");
    }

    public double getDailyBudgetUsd() {
        return dailyBudgetUsd;
    }

    public void setDailyBudgetUsd(double dailyBudgetUsd) {
        this.dailyBudgetUsd = nonNegative(dailyBudgetUsd, "dailyBudgetUsd");
    }

    public double getMaxCostPerRunUsd() {
        return maxCostPerRunUsd;
    }

    public void setMaxCostPerRunUsd(double maxCostPerRunUsd) {
        this.maxCostPerRunUsd = nonNegative(maxCostPerRunUsd, "maxCostPerRunUsd");
    }

    public String getProposalMode() {
        return proposalMode;
    }

    public void setProposalMode(String proposalMode) {
        String value = proposalMode == null ? "" : proposalMode.trim();
        if (!value.equals("ai-gateway") && !value.equals("http")) {
            throw new IllegalArgumentException("proposalMode must be ai-gateway or http.");
        }
        this.proposalMode = value;
    }

    public String getProposalUrl() {
        return proposalUrl;
    }

    public void setProposalUrl(String proposalUrl) {
        this.proposalUrl = text(proposalUrl, 500, "proposalUrl");
    }

    public String getProposalToken() {
        return proposalToken;
    }

    public void setProposalToken(String proposalToken) {
        this.proposalToken = secret(proposalToken, "proposalToken");
    }

    public String getValidatorUrl() {
        return validatorUrl;
    }

    public void setValidatorUrl(String validatorUrl) {
        this.validatorUrl = text(validatorUrl, 500, "validatorUrl");
    }

    public String getValidatorToken() {
        return validatorToken;
    }

    public void setValidatorToken(String validatorToken) {
        this.validatorToken = secret(validatorToken, "validatorToken");
    }

    public String getContextUrl() {
        return contextUrl;
    }

    public void setContextUrl(String contextUrl) {
        this.contextUrl = text(contextUrl, 500, "contextUrl");
    }

    public String getContextToken() {
        return contextToken;
    }

    public void setContextToken(String contextToken) {
        this.contextToken = secret(contextToken, "contextToken");
    }

    public String getResearchJobsUrl() {
        return researchJobsUrl;
    }

    public void setResearchJobsUrl(String researchJobsUrl) {
        this.researchJobsUrl = text(researchJobsUrl, 500, "researchJobsUrl");
    }

    public String getResearchJobsToken() {
        return researchJobsToken;
    }

    public void setResearchJobsToken(String researchJobsToken) {
        this.researchJobsToken = secret(researchJobsToken, "researchJobsToken");
    }

    private static int bounded(int value, int minimum, int maximum, String field) {
        if (value < minimum || value > maximum) {
            throw new IllegalArgumentException(field + " must be between " + minimum + " and " + maximum + ".");
        }
        return value;
    }

    private static long atLeast(long value, long minimum, String field) {
        if (value < minimum) throw new IllegalArgumentException(field + " must be at least " + minimum + ".");
        return value;
    }

    private static double nonNegative(double value, String field) {
        if (!Double.isFinite(value) || value < 0) {
            throw new IllegalArgumentException(field + " must be a finite non-negative number.");
        }
        return value;
    }

    private static String text(String value, int maximum, String field) {
        String normalized = value == null ? "" : value.trim();
        if (normalized.length() > maximum) {
            throw new IllegalArgumentException(field + " is too long.");
        }
        return normalized;
    }

    private static String secret(String value, String field) {
        String normalized = value == null ? "" : value;
        if (normalized.length() > 2_048 || normalized.chars().anyMatch(character -> character < 32)) {
            throw new IllegalArgumentException(field + " is invalid.");
        }
        return normalized;
    }
}
