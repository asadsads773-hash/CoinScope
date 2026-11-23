package com.stockvision.storage;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** Cold archive I/O and deletion must not delay paper or live strategy polling. */
@Configuration(proxyBeanMethods = false)
class MarketStorageScheduling {
    @Bean
    ThreadPoolTaskScheduler taskScheduler() {
        return scheduler("coinscope-scheduled-");
    }

    @Bean
    ThreadPoolTaskScheduler marketStorageScheduler() {
        return scheduler("market-storage-");
    }

    private static ThreadPoolTaskScheduler scheduler(String prefix) {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix(prefix);
        return scheduler;
    }
}
