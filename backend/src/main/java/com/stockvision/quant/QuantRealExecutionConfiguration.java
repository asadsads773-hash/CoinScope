package com.stockvision.quant;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
class QuantRealExecutionConfiguration {
    @Bean
    QuantLiveRepository quantRealRepository(JdbcTemplate jdbc, ObjectMapper mapper, QuantLiveSchema schema) {
        return new QuantLiveRepository(jdbc, mapper, schema, OkxTradingEnvironment.REAL);
    }

    @Bean
    OkxTradingGateway quantRealGateway(ObjectMapper mapper,
            @Value("${OKX_REAL_API_KEY:}") String apiKey, @Value("${OKX_REAL_SECRET_KEY:}") String secretKey,
            @Value("${OKX_REAL_PASSPHRASE:}") String passphrase, @Value("${OKX_REAL_HTTP_PROXY:}") String realProxy,
            @Value("${coinscope.okx.http-proxy:}") String marketProxy) {
        return new OkxTradingGateway(mapper, OkxTradingGateway.privateHttpClient(realProxy, "OKX_REAL_HTTP_PROXY"),
                OkxTradingGateway.publicHttpClient(marketProxy), "https://openapi.okx.com",
                apiKey, secretKey, passphrase, Clock.systemUTC(), false, OkxTradingEnvironment.REAL);
    }

    @Bean
    QuantLiveService quantRealLiveService(@Qualifier("quantRealRepository") QuantLiveRepository repository,
            QuantTradingService history, QuantServiceClient runtime, ObjectMapper mapper,
            @Qualifier("quantRealGateway") OkxTradingGateway gateway) {
        return new QuantLiveService(repository, history, runtime, gateway, mapper, Clock.systemUTC(), OkxTradingEnvironment.REAL);
    }

    @Bean
    QuantIncomeService quantRealIncomeService(@Qualifier("quantRealRepository") QuantLiveRepository repository,
            @Qualifier("quantRealGateway") OkxTradingGateway gateway, ObjectMapper mapper) {
        return new QuantIncomeService(gateway, mapper, Clock.systemUTC(), repository, OkxTradingEnvironment.REAL);
    }

    @Bean
    QuantIncomeAttributionService quantRealIncomeAttributionService(
            @Qualifier("quantRealIncomeService") QuantIncomeService income,
            @Qualifier("quantRealRepository") QuantLiveRepository repository,
            JdbcTemplate jdbc, @Qualifier("quantRealGateway") OkxTradingGateway gateway, ObjectMapper mapper) {
        return new QuantIncomeAttributionService(income, repository, jdbc, gateway, mapper, Clock.systemUTC(),
                OkxTradingEnvironment.REAL);
    }

    @Bean
    ThreadPoolTaskScheduler quantRealScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("coinscope-real-");
        return scheduler;
    }
}
