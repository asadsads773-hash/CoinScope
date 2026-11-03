package com.stockvision.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class OkxPublicClientTest {
    private MockRestServiceServer server;
    private OkxPublicClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://market.example.test");
        server = MockRestServiceServer.bindTo(builder).build();
        client = new OkxPublicClient(builder.build());
    }

    @Test
    void acceptsAValidDataArray() {
        response("{\"code\":\"0\",\"data\":[[\"123\"]]}");

        JsonNode data = client.get("/candles", Map.of());

        assertThat(data.isArray()).isTrue();
        assertThat(data.get(0).get(0).asText()).isEqualTo("123");
        server.verify();
    }

    @Test
    void acceptsAGenuinelyEmptyDataArray() {
        response("{\"code\":\"0\",\"data\":[]}");

        assertThat(client.get("/candles", Map.of())).isEmpty();
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"code\":\"0\"}",
            "{\"code\":\"0\",\"data\":null}",
            "{\"code\":\"0\",\"data\":{}}",
            "{\"code\":\"0\",\"data\":\"[]\"}",
            "{\"code\":\"0\",\"data\":false}"
    })
    void rejectsMissingOrNonArrayDataAsBadGateway(String body) {
        response(body);

        assertThatThrownBy(() -> client.get("/candles", Map.of()))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        exception -> assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
        server.verify();
    }

    private void response(String body) {
        server.expect(requestTo("https://market.example.test/candles"))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
    }
    @ParameterizedTest
    @ValueSource(ints = {429, 503})
    void transientHttpReadFailureIsDistinctFromInvalidData(int code) {
        server.expect(requestTo("https://market.example.test/candles"))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withStatus(HttpStatus.valueOf(code)));
        assertThatThrownBy(() -> client.get("/candles", Map.of()))
                .isInstanceOf(com.stockvision.common.TransientReadException.class);
    }
}
