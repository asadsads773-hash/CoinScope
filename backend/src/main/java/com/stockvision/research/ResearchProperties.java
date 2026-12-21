package com.stockvision.research;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Dedicated connection to the isolated research job service. Disabled unless explicitly configured. */
@ConfigurationProperties("coinscope.research")
public class ResearchProperties {
    private String apiUrl = "";
    private String apiToken = "";
    private String serviceName = "coinscope-research-api";
    private boolean jobsEnabled;
    private boolean scheduleEnabled;
    private long connectTimeoutMs = 2_000;
    private long readTimeoutMs = 10_000;
    private long scheduleInitialDelayMs = 20_000;
    private long scheduleDelayMs = 900_000;
    private long closeGraceMs = 90_000;
    private int scheduleMaxCatchUpBuckets = 6;
    private int scheduleMaxAttempts = 6;
    private int maxRequestBytes = 4_096;
    private int maxSubmitBytes = 524_288;
    private int maxResponseBytes = 8 * 1024 * 1024;
    private int maxEventsPerBatch = 200;
    private int maxListLimit = 100;
    private long eventHeartbeatMs = 15_000;
    private long eventPollMs = 2_000;
    private long eventStreamTimeoutMs = 300_000;
    private int maxStreamsPerPrincipal = 2;
    private long workerStaleAfterMs = 90_000;

    public boolean configured() {
        return apiUrl != null && !apiUrl.isBlank();
    }

    public String getApiUrl() { return apiUrl; }
    public void setApiUrl(String apiUrl) { this.apiUrl = apiUrl == null ? "" : apiUrl.trim(); }
    public String getApiToken() { return apiToken; }
    public void setApiToken(String apiToken) { this.apiToken = apiToken == null ? "" : apiToken.trim(); }
    public String getServiceName() { return serviceName; }
    public void setServiceName(String serviceName) {
        this.serviceName = serviceName == null || serviceName.isBlank() ? "coinscope-research-api" : serviceName.trim();
    }
    public boolean isJobsEnabled() { return jobsEnabled; }
    public void setJobsEnabled(boolean jobsEnabled) { this.jobsEnabled = jobsEnabled; }
    public boolean isScheduleEnabled() { return scheduleEnabled; }
    public void setScheduleEnabled(boolean scheduleEnabled) { this.scheduleEnabled = scheduleEnabled; }
    public long getConnectTimeoutMs() { return connectTimeoutMs; }
    public void setConnectTimeoutMs(long connectTimeoutMs) { this.connectTimeoutMs = between("connect-timeout-ms", connectTimeoutMs, 100, 60_000); }
    public long getReadTimeoutMs() { return readTimeoutMs; }
    public void setReadTimeoutMs(long readTimeoutMs) { this.readTimeoutMs = between("read-timeout-ms", readTimeoutMs, 100, 180_000); }
    public long getScheduleInitialDelayMs() { return scheduleInitialDelayMs; }
    public void setScheduleInitialDelayMs(long scheduleInitialDelayMs) {
        this.scheduleInitialDelayMs = between("schedule-initial-delay-ms", scheduleInitialDelayMs, 0, 86_400_000);
    }
    public long getScheduleDelayMs() { return scheduleDelayMs; }
    public void setScheduleDelayMs(long scheduleDelayMs) {
        this.scheduleDelayMs = between("schedule-delay-ms", scheduleDelayMs, 1_000, 86_400_000);
    }
    public long getCloseGraceMs() { return closeGraceMs; }
    public void setCloseGraceMs(long closeGraceMs) {
        this.closeGraceMs = between("close-grace-ms", closeGraceMs, 0, 3_600_000);
    }
    public int getScheduleMaxCatchUpBuckets() { return scheduleMaxCatchUpBuckets; }
    public void setScheduleMaxCatchUpBuckets(int scheduleMaxCatchUpBuckets) {
        this.scheduleMaxCatchUpBuckets = (int) between("schedule-max-catch-up-buckets",
                scheduleMaxCatchUpBuckets, 1, 42);
    }
    public int getScheduleMaxAttempts() { return scheduleMaxAttempts; }
    public void setScheduleMaxAttempts(int scheduleMaxAttempts) {
        this.scheduleMaxAttempts = (int) between("schedule-max-attempts", scheduleMaxAttempts, 1, 20);
    }
    public int getMaxRequestBytes() { return maxRequestBytes; }
    public void setMaxRequestBytes(int maxRequestBytes) {
        this.maxRequestBytes = (int) between("max-request-bytes", maxRequestBytes, 256, 1_048_576);
    }
    public int getMaxSubmitBytes() { return maxSubmitBytes; }
    public void setMaxSubmitBytes(int maxSubmitBytes) {
        this.maxSubmitBytes = (int) between("max-submit-bytes", maxSubmitBytes, 4_096, 4 * 1024 * 1024);
    }
    public int getMaxResponseBytes() { return maxResponseBytes; }
    public void setMaxResponseBytes(int maxResponseBytes) {
        this.maxResponseBytes = (int) between("max-response-bytes", maxResponseBytes, 1_024, 64 * 1024 * 1024);
    }
    public int getMaxEventsPerBatch() { return maxEventsPerBatch; }
    public void setMaxEventsPerBatch(int maxEventsPerBatch) {
        this.maxEventsPerBatch = (int) between("max-events-per-batch", maxEventsPerBatch, 1, 1_000);
    }
    public int getMaxListLimit() { return maxListLimit; }
    public void setMaxListLimit(int maxListLimit) {
        this.maxListLimit = (int) between("max-list-limit", maxListLimit, 1, 500);
    }
    public long getEventHeartbeatMs() { return eventHeartbeatMs; }
    public void setEventHeartbeatMs(long eventHeartbeatMs) {
        this.eventHeartbeatMs = between("event-heartbeat-ms", eventHeartbeatMs, 1_000, 60_000);
    }
    public long getEventPollMs() { return eventPollMs; }
    public void setEventPollMs(long eventPollMs) {
        this.eventPollMs = between("event-poll-ms", eventPollMs, 100, 60_000);
    }
    public long getEventStreamTimeoutMs() { return eventStreamTimeoutMs; }
    public void setEventStreamTimeoutMs(long eventStreamTimeoutMs) {
        this.eventStreamTimeoutMs = between("event-stream-timeout-ms", eventStreamTimeoutMs, 10_000, 3_600_000);
    }
    public int getMaxStreamsPerPrincipal() { return maxStreamsPerPrincipal; }
    public void setMaxStreamsPerPrincipal(int maxStreamsPerPrincipal) {
        this.maxStreamsPerPrincipal = (int) between("max-streams-per-principal", maxStreamsPerPrincipal, 1, 32);
    }
    public long getWorkerStaleAfterMs() { return workerStaleAfterMs; }
    public void setWorkerStaleAfterMs(long workerStaleAfterMs) {
        this.workerStaleAfterMs = between("worker-stale-after-ms", workerStaleAfterMs, 5_000, 3_600_000);
    }

    private static long between(String name, long value, long min, long max) {
        if (value < min || value > max) throw new IllegalArgumentException(name + " must be between " + min + " and " + max + ".");
        return value;
    }
}
