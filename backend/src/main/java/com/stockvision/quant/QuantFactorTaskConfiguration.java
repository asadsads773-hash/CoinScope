package com.stockvision.quant;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(QuantFactorTaskProperties.class)
class QuantFactorTaskConfiguration {
    @Bean("quantFactorTaskScheduler")
    ThreadPoolTaskScheduler quantFactorTaskScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("coinscope-factor-task-");
        return scheduler;
    }
}
