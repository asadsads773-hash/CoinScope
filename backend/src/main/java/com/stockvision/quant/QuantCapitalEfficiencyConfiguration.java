package com.stockvision.quant;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(QuantCapitalEfficiencyProperties.class)
class QuantCapitalEfficiencyConfiguration {
    @Bean
    QuantCapitalEfficiencyService quantDemoCapitalEfficiencyService(
            @Qualifier("quantDemoEquitySnapshotSource") QuantEquitySnapshotSource source,
            QuantEquitySnapshotRepository snapshots,
            QuantEquitySnapshotProperties snapshotProperties,
            @Qualifier("quantIncomeCalendarStore") QuantIncomeCalendarStore ledger,
            QuantCapitalEfficiencyProperties properties,
            ObjectMapper mapper) {
        return new QuantCapitalEfficiencyService(source, snapshots, snapshotProperties, ledger,
                properties, mapper, Clock.systemUTC());
    }

    @Bean
    QuantCapitalEfficiencyService quantRealCapitalEfficiencyService(
            @Qualifier("quantRealEquitySnapshotSource") QuantEquitySnapshotSource source,
            QuantEquitySnapshotRepository snapshots,
            QuantEquitySnapshotProperties snapshotProperties,
            @Qualifier("quantRealIncomeCalendarStore") QuantIncomeCalendarStore ledger,
            QuantCapitalEfficiencyProperties properties,
            ObjectMapper mapper) {
        return new QuantCapitalEfficiencyService(source, snapshots, snapshotProperties, ledger,
                properties, mapper, Clock.systemUTC());
    }
}
