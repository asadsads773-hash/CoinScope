package com.stockvision.quant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

final class QuantIncomeCalendarWorker {
    private static final Logger log = LoggerFactory.getLogger(QuantIncomeCalendarWorker.class);

    private final QuantIncomeCalendarProperties properties;
    private final QuantIncomeCalendarService demo;
    private final QuantIncomeCalendarService real;

    QuantIncomeCalendarWorker(QuantIncomeCalendarProperties properties, QuantIncomeCalendarService demo,
                              QuantIncomeCalendarService real) {
        this.properties = properties;
        this.demo = demo;
        this.real = real;
    }

    @Scheduled(initialDelayString = "${coinscope.income-calendar.initial-delay-ms:60000}",
            fixedDelayString = "${coinscope.income-calendar.scan-delay-ms:900000}",
            scheduler = "incomeCalendarScheduler")
    void syncDemo() {
        sync("DEMO", demo, OkxTradingEnvironment.DEMO);
    }

    @Scheduled(initialDelayString = "${coinscope.income-calendar.initial-delay-ms:60000}",
            fixedDelayString = "${coinscope.income-calendar.scan-delay-ms:900000}",
            scheduler = "incomeCalendarScheduler")
    void syncReal() {
        sync("REAL", real, OkxTradingEnvironment.REAL);
    }

    private void sync(String label, QuantIncomeCalendarService service, OkxTradingEnvironment environment) {
        if (!properties.isReadEnabled() || !properties.syncEnabledFor(environment)) return;
        try {
            service.sync(null);
        } catch (RuntimeException exception) {
            log.warn("盈亏日历 {} 增量同步未完成：{}", label, exception.getMessage());
        }
    }
}
