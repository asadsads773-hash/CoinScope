package com.stockvision.quant;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AiGatewayProperties.class)
public class AiGatewayConfiguration {
    @Bean
    AiCallSchema aiCallSchema(JdbcTemplate jdbc) {
        return new AiCallSchema(jdbc);
    }

    @Bean
    AiInputRedactor aiInputRedactor(ObjectMapper mapper) {
        return new AiInputRedactor(mapper);
    }

    @Bean
    @DependsOn("aiCallSchema")
    AiCallLedger aiCallLedger(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                              AiGatewayProperties properties) {
        return new AiCallLedger(jdbc, transactionManager, properties, Clock.systemUTC());
    }

    @Bean
    AiWorkerClient aiWorkerClient(
            @Value("${BTC_MONTHLY_REVIEW_URL:http://btc-monthly-review:8093}") String baseUrl,
            AiGatewayProperties properties, ObjectMapper mapper) {
        return new AiWorkerClient(baseUrl, properties.getGatewayToken(), properties.getTimeoutMs(), mapper);
    }

    @Bean
    AiGatewayService aiGatewayService(AiWorkerClient worker, AiCallLedger ledger,
                                      AiInputRedactor redactor, AiGatewayProperties properties,
                                      ObjectMapper mapper) {
        AiGatewayService service = new AiGatewayService(
                worker, ledger, redactor, properties, mapper, Clock.systemUTC());
        service.recoverStaleCalls();
        return service;
    }
}
