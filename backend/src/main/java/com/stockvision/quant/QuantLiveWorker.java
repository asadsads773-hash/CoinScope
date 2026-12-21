package com.stockvision.quant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class QuantLiveWorker {
    private static final Logger LOGGER = LoggerFactory.getLogger(QuantLiveWorker.class);
    private final QuantLiveService service;
    private final QuantLiveService realService;
    private final ObjectProvider<TaskHeartbeatRegistry> heartbeats;

    QuantLiveWorker(QuantLiveService service, @Qualifier("quantRealLiveService") QuantLiveService realService,
                    ObjectProvider<TaskHeartbeatRegistry> heartbeats) {
        this.service = service;
        this.realService = realService;
        this.heartbeats = heartbeats;
    }

    @Scheduled(initialDelay = 5000, fixedDelay = 5000)
    void poll() {
        run(TaskHeartbeatRegistry.DEMO_STRATEGY, service);
    }

    @Scheduled(initialDelay = 5000, fixedDelay = 5000, scheduler = "quantRealScheduler")
    void pollReal() {
        run(TaskHeartbeatRegistry.REAL_STRATEGY, realService);
    }

    private void run(String name, QuantLiveService target) {
        try {
            TaskHeartbeatRegistry registry = heartbeats.getIfAvailable();
            Runnable task = target::poll;
            if (registry == null) task.run();
            else registry.run(name, task);
        } catch (RuntimeException exception) {
            LOGGER.warn("Strategy poll will retry", exception);
        }
    }
}
