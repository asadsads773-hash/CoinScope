package com.stockvision.quant;

import org.springframework.scheduling.annotation.Scheduled;

class QuantResearchBacktestWorker {
    private final QuantResearchJobService service;

    QuantResearchBacktestWorker(QuantResearchJobService service) {
        this.service = service;
    }

    @Scheduled(initialDelayString = "${coinscope.research-jobs.initial-delay-ms:3000}",
            fixedDelayString = "${coinscope.research-jobs.worker-delay-ms:2000}",
            scheduler = "quantResearchJobScheduler")
    void runOnce() {
        service.processNext();
    }
}
