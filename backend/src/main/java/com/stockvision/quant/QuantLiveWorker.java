package com.stockvision.quant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class QuantLiveWorker {
    private static final Logger LOGGER = LoggerFactory.getLogger(QuantLiveWorker.class);
    private final QuantLiveService service;
    QuantLiveWorker(QuantLiveService service) { this.service = service; }
    @Scheduled(initialDelay = 5000, fixedDelay = 5000)
    void poll() {
        try { service.poll(); }
        catch (RuntimeException exception) { LOGGER.warn("Strategy poll will retry", exception); }
    }
}
