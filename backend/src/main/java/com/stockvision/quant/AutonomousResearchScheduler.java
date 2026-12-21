package com.stockvision.quant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

class AutonomousResearchScheduler {
    private static final Logger log = LoggerFactory.getLogger(AutonomousResearchScheduler.class);
    private final AutonomousResearchProperties properties;
    private final AutonomousResearchService service;

    AutonomousResearchScheduler(AutonomousResearchProperties properties, AutonomousResearchService service) {
        this.properties = properties;
        this.service = service;
    }

    @Scheduled(initialDelayString = "${coinscope.autonomous-research.initial-delay-ms:60000}",
            fixedDelayString = "${coinscope.autonomous-research.poll-delay-ms:30000}",
            scheduler = "autonomousResearchScheduler")
    void poll() {
        if (!properties.isEnabled() || !properties.isScheduleEnabled()) return;
        try {
            service.runOnce();
        } catch (RuntimeException error) {
            log.warn("autonomous research scheduler poll failed: {}", error.getClass().getSimpleName());
        }
    }
}
