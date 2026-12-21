package com.stockvision.research;

import java.time.Duration;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.web.client.RestClient;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ResearchProperties.class)
public class ResearchConfiguration {
    @Bean
    Clock systemClock() {
        return Clock.systemUTC();
    }

    @Bean("researchRestClient")
    RestClient researchRestClient(RestClient.Builder builder, ResearchProperties properties) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofMillis(properties.getConnectTimeoutMs()));
        factory.setReadTimeout(Duration.ofMillis(properties.getReadTimeoutMs()));
        // A placeholder keeps startup independent from the optional research service. Requests are
        // rejected before they reach the transport unless jobs are explicitly enabled and configured.
        String baseUrl = properties.configured() ? trimSlash(properties.getApiUrl()) : "http://127.0.0.1:1";
        return builder.baseUrl(baseUrl).requestFactory(factory).build();
    }

    @Bean("researchJobTaskScheduler")
    ThreadPoolTaskScheduler researchJobScheduler(
            @Value("${coinscope.research.schedule-thread-prefix:research-job-}") String prefix) {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix(prefix);
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(10);
        return scheduler;
    }

    @Bean("researchEventScheduler")
    ThreadPoolTaskScheduler researchEventScheduler(
            @Value("${coinscope.research.event-thread-prefix:research-event-}") String prefix) {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(4);
        scheduler.setThreadNamePrefix(prefix);
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        return scheduler;
    }

    private static String trimSlash(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }
}
