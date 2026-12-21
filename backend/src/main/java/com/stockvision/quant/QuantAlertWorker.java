package com.stockvision.quant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class QuantAlertWorker {
    private static final Logger LOGGER = LoggerFactory.getLogger(QuantAlertWorker.class);
    private final QuantSafetyService demoSafety;
    private final QuantSafetyService realSafety;

    QuantAlertWorker(@Qualifier("quantDemoSafetyService") QuantSafetyService demoSafety,
                     @Qualifier("quantRealSafetyService") QuantSafetyService realSafety) {
        this.demoSafety = demoSafety;
        this.realSafety = realSafety;
    }

    @Scheduled(initialDelayString = "${coinscope.alerts.initial-delay-ms:15000}",
            fixedDelayString = "${coinscope.alerts.evaluate-delay-ms:30000}")
    void evaluateDemoAlerts() {
        evaluate(demoSafety);
    }

    @Scheduled(initialDelayString = "${coinscope.alerts.initial-delay-ms:15000}",
            fixedDelayString = "${coinscope.alerts.evaluate-delay-ms:30000}",
            scheduler = "quantRealScheduler")
    void evaluateRealAlerts() {
        evaluate(realSafety);
    }

    private void evaluate(QuantSafetyService safety) {
        try {
            safety.evaluateConfiguredAccounts();
        } catch (RuntimeException failure) {
            LOGGER.warn("Alert evaluation will retry", failure);
        }
    }
}
