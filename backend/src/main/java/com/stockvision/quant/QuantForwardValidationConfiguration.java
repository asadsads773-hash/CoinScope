package com.stockvision.quant;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(QuantForwardValidationProperties.class)
class QuantForwardValidationConfiguration {
    @Bean
    QuantForwardValidationStore quantForwardValidationStore(
            JdbcTemplate jdbc, ObjectMapper mapper, PlatformTransactionManager transactionManager) {
        return new QuantForwardValidationStore(jdbc, mapper, OkxTradingEnvironment.DEMO,
                transactionManager);
    }

    @Bean
    QuantForwardValidationService quantForwardValidationService(
            @Qualifier("quantLiveRepository") QuantLiveRepository repository,
            OKXDemoGateway gateway,
            @Qualifier("quantIncomeCalendarStore") QuantIncomeCalendarStore ledger,
            QuantForwardValidationStore store,
            QuantStrategyLifecycleRepository lifecycle,
            QuantForwardValidationProperties properties,
            ObjectMapper mapper) {
        return new QuantForwardValidationService(repository, gateway, ledger, store, lifecycle,
                properties, mapper, Clock.systemUTC());
    }

    @Bean("forwardValidationScheduler")
    ThreadPoolTaskScheduler forwardValidationScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("coinscope-forward-validation-");
        return scheduler;
    }

    @Bean
    QuantForwardValidationWorker quantForwardValidationWorker(
            QuantForwardValidationProperties properties, QuantForwardValidationService service) {
        return new QuantForwardValidationWorker(properties, service);
    }
}
