package com.stockvision.quant;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/** Optional isolated runtime for item 23; absent URL keeps the existing quant:8091 path. */
@Configuration
class QuantResearchComputeConfiguration {
    @Bean("quantResearchRestClient")
    RestClient quantResearchRestClient(RestClient.Builder builder,
            @Value("${quant.research-service-url:${quant.service-url:http://localhost:8091}}") String baseUrl,
            @Value("${quant.service-token:}") String serviceToken) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(60));
        return serviceToken == null || serviceToken.isBlank()
                ? builder.baseUrl(baseUrl).requestFactory(factory).build()
                : builder.defaultHeader("X-Quant-Service-Token", serviceToken)
                        .baseUrl(baseUrl).requestFactory(factory).build();
    }
}
