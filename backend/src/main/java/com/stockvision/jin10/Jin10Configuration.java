package com.stockvision.jin10;

import java.net.http.HttpClient;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(Jin10Properties.class)
public class Jin10Configuration {
    @Bean
    HttpClient jin10HttpClient(Jin10Properties properties) {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(properties.getGateway().getConnectTimeout())
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    @Bean
    Jin10GuestAuth jin10GuestAuth(Jin10Properties properties, HttpClient jin10HttpClient) {
        return new Jin10GuestAuth(properties, jin10HttpClient);
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    Jin10QuoteGateway jin10QuoteGateway(Jin10Properties properties, Jin10GuestAuth guestAuth,
            HttpClient jin10HttpClient) {
        return new Jin10QuoteGateway(properties, guestAuth, jin10HttpClient);
    }

    @Bean
    Jin10MarketService jin10MarketService(Jin10Properties properties, Jin10QuoteGateway quoteGateway,
            HttpClient jin10HttpClient, ObjectMapper objectMapper) {
        return new Jin10MarketService(properties, quoteGateway, jin10HttpClient, objectMapper);
    }

}
