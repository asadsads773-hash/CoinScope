package com.stockvision.quant;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class QuantSafetyConfiguration {
    @Bean
    QuantEmergencyService quantDemoEmergencyService(
            @Qualifier("quantLiveService") QuantLiveService live,
            @Qualifier("quantLiveRepository") QuantLiveRepository repository,
            OKXDemoGateway gateway, ObjectMapper mapper) {
        return new QuantEmergencyService(live, repository, gateway, mapper,
                OkxTradingEnvironment.DEMO, Clock.systemUTC());
    }

    @Bean
    QuantEmergencyService quantRealEmergencyService(
            @Qualifier("quantRealLiveService") QuantLiveService live,
            @Qualifier("quantRealRepository") QuantLiveRepository repository,
            @Qualifier("quantRealGateway") OkxTradingGateway gateway, ObjectMapper mapper) {
        return new QuantEmergencyService(live, repository, gateway, mapper,
                OkxTradingEnvironment.REAL, Clock.systemUTC());
    }

    @Bean
    QuantSafetyService quantDemoSafetyService(
            @Qualifier("quantLiveService") QuantLiveService live,
            @Qualifier("quantDemoEmergencyService") QuantEmergencyService emergency,
            @Qualifier("quantIncomeService") QuantIncomeService income,
            @Qualifier("quantLiveRepository") QuantLiveRepository repository,
            ObjectMapper mapper) {
        return new QuantSafetyService(live, emergency, income, repository, mapper,
                OkxTradingEnvironment.DEMO, Clock.systemUTC());
    }

    @Bean
    QuantSafetyService quantRealSafetyService(
            @Qualifier("quantRealLiveService") QuantLiveService live,
            @Qualifier("quantRealEmergencyService") QuantEmergencyService emergency,
            @Qualifier("quantRealIncomeService") QuantIncomeService income,
            @Qualifier("quantRealRepository") QuantLiveRepository repository,
            ObjectMapper mapper) {
        return new QuantSafetyService(live, emergency, income, repository, mapper,
                OkxTradingEnvironment.REAL, Clock.systemUTC());
    }

    @Bean
    QuantRiskAdmission quantDemoRiskAdmission(
            @Qualifier("quantDemoSafetyService") QuantSafetyService safety) {
        return admission(safety);
    }

    @Bean
    QuantRiskAdmission quantRealRiskAdmission(
            @Qualifier("quantRealSafetyService") QuantSafetyService safety) {
        return admission(safety);
    }

    private static QuantRiskAdmission admission(QuantSafetyService safety) {
        return new QuantRiskAdmission() {
            @Override
            public void requireNewRisk(String accountId, com.fasterxml.jackson.databind.JsonNode snapshot,
                                       QuantRiskProposal proposal) {
                safety.requireNewRisk(accountId, snapshot, proposal);
            }

            @Override
            public OkxTradingEnvironment environment() {
                return safety.environment();
            }
        };
    }
}
