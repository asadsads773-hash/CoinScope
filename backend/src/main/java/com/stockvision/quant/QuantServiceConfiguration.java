package com.stockvision.quant;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration
public class QuantServiceConfiguration {
    @Bean
    RestClient quantRestClient(RestClient.Builder builder,
            @Value("${quant.service-url:http://localhost:8091}") String baseUrl) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(60));
        return builder.baseUrl(baseUrl).requestFactory(factory).build();
    }
}
