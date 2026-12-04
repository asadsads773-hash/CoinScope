package com.stockvision.quant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class QuantLiveWorker {
    private static final Logger LOGGER = LoggerFactory.getLogger(QuantLiveWorker.class);
    private final QuantLiveService service;
    private final QuantLiveService realService;
    QuantLiveWorker(QuantLiveService service, @Qualifier("quantRealLiveService") QuantLiveService realService) {
        this.service = service;
        this.realService = realService;
    }
    @Scheduled(initialDelay = 5000, fixedDelay = 5000)
    void poll() {
        try { service.poll(); }
        catch (RuntimeException exception) { LOGGER.warn("Strategy poll will retry", exception); }
    }
    @Scheduled(initialDelay = 5000, fixedDelay = 5000, scheduler = "quantRealScheduler")
    void pollReal() {
        try { realService.poll(); }
        catch (RuntimeException exception) { LOGGER.warn("Real strategy poll will retry", exception); }
    }
}
