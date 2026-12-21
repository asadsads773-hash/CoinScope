package com.stockvision.quant;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(QuantEquitySnapshotProperties.class)
class QuantEquitySnapshotConfiguration {
    @Bean
    QuantEquitySnapshotSource quantDemoEquitySnapshotSource(OKXDemoGateway gateway, ObjectMapper mapper,
                                                             QuantEquitySnapshotProperties properties) {
        return new OkxQuantEquitySnapshotSource(gateway, mapper, properties);
    }

    @Bean
    QuantEquitySnapshotSource quantRealEquitySnapshotSource(
            @Qualifier("quantRealGateway") OkxTradingGateway gateway, ObjectMapper mapper,
            QuantEquitySnapshotProperties properties) {
        return new OkxQuantEquitySnapshotSource(gateway, mapper, properties);
    }

    @Bean
    QuantEquitySnapshotService quantDemoEquitySnapshotService(
            @Qualifier("quantDemoEquitySnapshotSource") QuantEquitySnapshotSource source,
            QuantEquitySnapshotRepository repository, QuantEquitySnapshotProperties properties,
            ObjectMapper mapper) {
        return new QuantEquitySnapshotService(source, repository, properties, mapper, Clock.systemUTC());
    }

    @Bean
    QuantEquitySnapshotService quantRealEquitySnapshotService(
            @Qualifier("quantRealEquitySnapshotSource") QuantEquitySnapshotSource source,
            QuantEquitySnapshotRepository repository, QuantEquitySnapshotProperties properties,
            ObjectMapper mapper) {
        return new QuantEquitySnapshotService(source, repository, properties, mapper, Clock.systemUTC());
    }

    @Bean("quantEquityScheduler")
    ThreadPoolTaskScheduler quantEquityScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("coinscope-equity-");
        return scheduler;
    }

    @Bean
    QuantEquitySnapshotWorker quantEquitySnapshotWorker(
            QuantEquitySnapshotProperties properties,
            @Qualifier("quantDemoEquitySnapshotService") QuantEquitySnapshotService demo,
            @Qualifier("quantRealEquitySnapshotService") QuantEquitySnapshotService real) {
        return new QuantEquitySnapshotWorker(properties, demo, real);
    }
}
