package com.stockvision.quant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** Optional read-only checkpointing; it never starts, stops, or trades a strategy. */
final class QuantForwardValidationWorker {
    private static final Logger log = LoggerFactory.getLogger(QuantForwardValidationWorker.class);

    private final QuantForwardValidationProperties properties;
    private final QuantForwardValidationService service;

    QuantForwardValidationWorker(QuantForwardValidationProperties properties,
                                 QuantForwardValidationService service) {
        this.properties = properties;
        this.service = service;
    }

    @Scheduled(initialDelayString = "${coinscope.forward-validation.initial-delay-ms:60000}",
            fixedDelayString = "${coinscope.forward-validation.sample-delay-ms:300000}",
            scheduler = "forwardValidationScheduler")
    void sample() {
        if (!properties.isSamplingEnabled()) return;
        try {
            service.sampleDue();
        } catch (RuntimeException exception) {
            log.warn("前向盈利验证只读采样未完成：{}", exception.getMessage());
        }
    }
}
