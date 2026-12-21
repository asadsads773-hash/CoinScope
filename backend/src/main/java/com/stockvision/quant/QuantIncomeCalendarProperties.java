package com.stockvision.quant;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("coinscope.income-calendar")
class QuantIncomeCalendarProperties {
    private boolean readEnabled = true;
    private boolean syncEnabled;
    private boolean realSyncEnabled;
    private int initialLookbackDays = 90;
    private int overlapDays = 2;
    private int maxPages = 200;
    private long scanBudgetMs = 120_000;
    private int maxDayItems = 500;
    private long initialDelayMs = 60_000;
    private long scanDelayMs = 900_000;

    boolean syncEnabledFor(OkxTradingEnvironment environment) {
        return syncEnabled && (environment == OkxTradingEnvironment.DEMO || realSyncEnabled);
    }

    public boolean isReadEnabled() {
        return readEnabled;
    }

    public void setReadEnabled(boolean readEnabled) {
        this.readEnabled = readEnabled;
    }

    public boolean isSyncEnabled() {
        return syncEnabled;
    }

    public void setSyncEnabled(boolean syncEnabled) {
        this.syncEnabled = syncEnabled;
    }

    public boolean isRealSyncEnabled() {
        return realSyncEnabled;
    }

    public void setRealSyncEnabled(boolean realSyncEnabled) {
        this.realSyncEnabled = realSyncEnabled;
    }

    public int getInitialLookbackDays() {
        return initialLookbackDays;
    }

    public void setInitialLookbackDays(int initialLookbackDays) {
        if (initialLookbackDays < 1 || initialLookbackDays > 365) {
            throw new IllegalArgumentException("Income calendar initialLookbackDays must be between 1 and 365.");
        }
        this.initialLookbackDays = initialLookbackDays;
    }

    public int getOverlapDays() {
        return overlapDays;
    }

    public void setOverlapDays(int overlapDays) {
        if (overlapDays < 0 || overlapDays > 30) {
            throw new IllegalArgumentException("Income calendar overlapDays must be between 0 and 30.");
        }
        this.overlapDays = overlapDays;
    }

    public int getMaxPages() {
        return maxPages;
    }

    public void setMaxPages(int maxPages) {
        if (maxPages < 1 || maxPages > 1000) {
            throw new IllegalArgumentException("Income calendar maxPages must be between 1 and 1000.");
        }
        this.maxPages = maxPages;
    }

    public long getScanBudgetMs() {
        return scanBudgetMs;
    }

    public void setScanBudgetMs(long scanBudgetMs) {
        if (scanBudgetMs < 1_000 || scanBudgetMs > 600_000) {
            throw new IllegalArgumentException("Income calendar scanBudgetMs must be between 1000 and 600000.");
        }
        this.scanBudgetMs = scanBudgetMs;
    }

    public int getMaxDayItems() {
        return maxDayItems;
    }

    public void setMaxDayItems(int maxDayItems) {
        if (maxDayItems < 1 || maxDayItems > 5_000) {
            throw new IllegalArgumentException("Income calendar maxDayItems must be between 1 and 5000.");
        }
        this.maxDayItems = maxDayItems;
    }

    public long getInitialDelayMs() {
        return initialDelayMs;
    }

    public void setInitialDelayMs(long initialDelayMs) {
        if (initialDelayMs < 0) throw new IllegalArgumentException("Income calendar initialDelayMs must not be negative.");
        this.initialDelayMs = initialDelayMs;
    }

    public long getScanDelayMs() {
        return scanDelayMs;
    }

    public void setScanDelayMs(long scanDelayMs) {
        if (scanDelayMs < 1_000) throw new IllegalArgumentException("Income calendar scanDelayMs must be at least 1000.");
        this.scanDelayMs = scanDelayMs;
    }
}
