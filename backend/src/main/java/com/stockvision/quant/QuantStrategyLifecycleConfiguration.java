package com.stockvision.quant;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(QuantStrategyLifecycleProperties.class)
class QuantStrategyLifecycleConfiguration {
    @Bean
    QuantStrategyLifecycleService quantStrategyLifecycleService(
            QuantStrategyLifecycleRepository repository,
            ObjectMapper mapper,
            QuantStrategyLifecycleProperties properties,
            PlatformTransactionManager transactionManager,
            ObjectProvider<QuantStrategyForwardEvidenceSource> forwardValidation,
            ObjectProvider<QuantResearchJobRepository> researchJobs,
            ObjectProvider<QuantOutOfSampleRepository> outOfSample) {
        return new QuantStrategyLifecycleService(repository, mapper, properties,
                transactionManager, Clock.systemUTC(), forwardValidation, researchJobs, outOfSample);
    }
}
