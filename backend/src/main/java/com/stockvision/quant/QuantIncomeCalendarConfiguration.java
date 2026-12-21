package com.stockvision.quant;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(QuantIncomeCalendarProperties.class)
class QuantIncomeCalendarConfiguration {
    @Bean
    QuantIncomeCalendarStore quantIncomeCalendarStore(JdbcTemplate jdbc, ObjectMapper mapper,
                                                       PlatformTransactionManager transactionManager) {
        return new QuantIncomeCalendarStore(jdbc, mapper, transactionManager, OkxTradingEnvironment.DEMO);
    }

    @Bean
    QuantIncomeCalendarStore quantRealIncomeCalendarStore(JdbcTemplate jdbc, ObjectMapper mapper,
                                                          PlatformTransactionManager transactionManager) {
        return new QuantIncomeCalendarStore(jdbc, mapper, transactionManager, OkxTradingEnvironment.REAL);
    }

    @Bean
    QuantIncomeCalendarService quantIncomeCalendarService(
            @Qualifier("quantIncomeCalendarStore") QuantIncomeCalendarStore store, OKXDemoGateway gateway,
            ObjectMapper mapper, QuantIncomeCalendarProperties properties) {
        return new QuantIncomeCalendarService(gateway, store, mapper, Clock.systemUTC(),
                OkxTradingEnvironment.DEMO, properties);
    }

    @Bean
    QuantIncomeCalendarService quantRealIncomeCalendarService(
            @Qualifier("quantRealIncomeCalendarStore") QuantIncomeCalendarStore store,
            @Qualifier("quantRealGateway") OkxTradingGateway gateway, ObjectMapper mapper,
            QuantIncomeCalendarProperties properties) {
        return new QuantIncomeCalendarService(gateway, store, mapper, Clock.systemUTC(),
                OkxTradingEnvironment.REAL, properties);
    }

    @Bean("incomeCalendarScheduler")
    ThreadPoolTaskScheduler incomeCalendarScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("coinscope-income-calendar-");
        return scheduler;
    }

    @Bean
    QuantIncomeCalendarWorker quantIncomeCalendarWorker(
            QuantIncomeCalendarProperties properties,
            @Qualifier("quantIncomeCalendarService") QuantIncomeCalendarService demo,
            @Qualifier("quantRealIncomeCalendarService") QuantIncomeCalendarService real) {
        return new QuantIncomeCalendarWorker(properties, demo, real);
    }
}
