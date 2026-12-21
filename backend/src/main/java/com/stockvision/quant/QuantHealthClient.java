package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
class QuantHealthClient {
    private final RestClient client;

    QuantHealthClient(@Qualifier("quantHealthRestClient") RestClient client) {
        this.client = client;
    }

    JsonNode health() {
        JsonNode response = client.get().uri("/health").retrieve().body(JsonNode.class);
        if (response == null || !response.isObject() || !"UP".equals(response.path("status").asText())) {
            throw new IllegalStateException("Invalid quant health response");
        }
        return response;
    }
}
