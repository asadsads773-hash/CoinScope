package com.stockvision.quant;

import org.springframework.scheduling.annotation.Scheduled;

class QuantEquitySnapshotWorker {
    private final QuantEquitySnapshotProperties properties;
    private final QuantEquitySnapshotService demo;
    private final QuantEquitySnapshotService real;

    QuantEquitySnapshotWorker(QuantEquitySnapshotProperties properties, QuantEquitySnapshotService demo,
                              QuantEquitySnapshotService real) {
        this.properties = properties;
        this.demo = demo;
        this.real = real;
    }

    @Scheduled(initialDelayString = "${coinscope.equity-snapshots.initial-delay-ms:15000}",
            fixedDelayString = "${coinscope.equity-snapshots.sample-delay-ms:300000}",
            scheduler = "quantEquityScheduler")
    void sampleEnabledAccounts() {
        if (properties.samplingEnabledFor(OkxTradingEnvironment.DEMO)) demo.sample();
        if (properties.samplingEnabledFor(OkxTradingEnvironment.REAL)) real.sample();
    }
}
