package com.stockvision.quant;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AutonomousResearchProperties.class)
class AutonomousResearchConfiguration {
    @Bean
    AutonomousResearchStore autonomousResearchStore(JdbcTemplate jdbc, ObjectMapper mapper) {
        return new AutonomousResearchStore(jdbc, mapper);
    }

    @Bean
    AutonomousResearchHttpClients autonomousResearchHttpClients(
            AutonomousResearchProperties properties, ObjectMapper mapper) {
        return new AutonomousResearchHttpClients(properties, mapper);
    }

    @Bean
    AutonomousResearchService autonomousResearchService(
            AutonomousResearchProperties properties, AutonomousResearchStore store,
            ObjectMapper mapper, AutonomousResearchHttpClients clients,
            AiGatewayService aiGateway) {
        AutonomousResearchPorts.ProposalPort proposalPort = "http".equals(properties.getProposalMode())
                ? clients : new AiGatewayProposalPort(aiGateway, mapper);
        return new AutonomousResearchService(properties, store, mapper, Clock.systemUTC(),
                proposalPort, clients, clients, clients);
    }

    @Bean("autonomousResearchScheduler")
    ThreadPoolTaskScheduler autonomousResearchScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("coinscope-ai-research-");
        return scheduler;
    }

    @Bean
    AutonomousResearchScheduler autonomousResearchSchedulerWorker(
            AutonomousResearchProperties properties, AutonomousResearchService service) {
        return new AutonomousResearchScheduler(properties, service);
    }
}
