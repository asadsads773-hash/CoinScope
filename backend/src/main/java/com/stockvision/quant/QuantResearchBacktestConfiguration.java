package com.stockvision.quant;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(QuantResearchJobProperties.class)
class QuantResearchBacktestConfiguration {
    @Bean("quantResearchJobScheduler")
    ThreadPoolTaskScheduler quantResearchJobScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("coinscope-research-job-");
        return scheduler;
    }

    @Bean
    QuantResearchBacktestWorker quantResearchBacktestWorker(QuantResearchJobService service) {
        return new QuantResearchBacktestWorker(service);
    }
}
