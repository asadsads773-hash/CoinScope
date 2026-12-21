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
            @Value("${quant.service-url:http://localhost:8091}") String baseUrl,
            @Value("${quant.service-token:}") String serviceToken) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(60));
        return withToken(builder, serviceToken).baseUrl(baseUrl).requestFactory(factory).build();
    }

    @Bean
    RestClient quantFactorRestClient(RestClient.Builder builder,
            @Value("${quant.factor-service-url:${quant.service-url:http://localhost:8091}}") String baseUrl,
            @Value("${quant.service-token:}") String serviceToken) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(15));
        return withToken(builder, serviceToken).baseUrl(baseUrl).requestFactory(factory).build();
    }

    @Bean
    RestClient quantHealthRestClient(RestClient.Builder builder,
            @Value("${quant.service-url:http://localhost:8091}") String baseUrl,
            @Value("${quant.service-token:}") String serviceToken) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(2));
        factory.setReadTimeout(Duration.ofSeconds(2));
        return withToken(builder, serviceToken).baseUrl(baseUrl).requestFactory(factory).build();
    }

    @Bean
    RestClient quantDriftRestClient(@Value("${quant.drift-service-url:http://quant-drift:8091}") String baseUrl,
            @Value("${quant.service-token:}") String serviceToken) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(2));
        factory.setReadTimeout(Duration.ofSeconds(60));
        return withToken(RestClient.builder(), serviceToken).baseUrl(baseUrl).requestFactory(factory).build();
    }

    private static RestClient.Builder withToken(RestClient.Builder builder, String serviceToken) {
        return serviceToken == null || serviceToken.isBlank()
                ? builder : builder.defaultHeader("X-Quant-Service-Token", serviceToken);
    }
}
