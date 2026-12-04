package com.stockvision.quant;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(value="btcEventSchedulerConfiguration", proxyBeanMethods=false)
class BtcEventScheduler {
    @Bean("btcEventScheduler") ThreadPoolTaskScheduler scheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("btc-event-");
        return scheduler;
    }
}
