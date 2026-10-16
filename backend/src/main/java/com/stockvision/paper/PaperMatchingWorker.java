package com.stockvision.paper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
class PaperMatchingWorker {
    private static final Logger LOGGER = LoggerFactory.getLogger(PaperMatchingWorker.class);
    private final PaperTradingService service;
    PaperMatchingWorker(PaperTradingService service) { this.service = service; }
    @Scheduled(initialDelay = 2000, fixedDelay = 2000)
    void match() {
        try { service.matchOpenOrders(); }
        catch (RuntimeException exception) { LOGGER.warn("Paper matching will retry after an error", exception); }
    }
}
