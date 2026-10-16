package com.stockvision.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

class PredictionClientTest {
    final ObjectMapper mapper=new ObjectMapper();MockRestServiceServer server;PredictionClient client;
    @BeforeEach void setup(){var builder=RestClient.builder().baseUrl("http://ml-service:8000");server=MockRestServiceServer.bindTo(builder).build();var rest=builder.build();client=new PredictionClient(rest,rest);}
    @Test void healthCheckIsCachedForPolling(){server.expect(requestTo("http://ml-service:8000/health")).andRespond(withSuccess("{\"status\":\"ok\"}",MediaType.APPLICATION_JSON));assertTrue(client.available());assertTrue(client.available());server.verify();}
    @Test void configMismatchPreserves409WithoutLeakingRawDownstreamBody(){server.expect(requestTo("http://ml-service:8000/predict")).andExpect(method(HttpMethod.POST)).andRespond(withStatus(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_JSON).body("{\"detail\":\"/srv/models/private-file.joblib internal traceback\"}"));var error=assertThrows(ResponseStatusException.class,()->client.predict(mapper.createObjectNode()));assertEquals(409,error.getStatusCode().value());assertFalse(error.getReason().contains("private-file"));server.verify();}
    @Test void badConfigAndServiceFailuresHaveSafeReadableErrors(){server.expect(requestTo("http://ml-service:8000/validate")).andRespond(withStatus(HttpStatus.UNPROCESSABLE_ENTITY).contentType(MediaType.TEXT_HTML).body("private-stack.example huge raw HTML"));var error=assertThrows(ResponseStatusException.class,()->client.validate(mapper.createObjectNode()));assertEquals(422,error.getStatusCode().value());assertFalse(error.getReason().contains("private-stack"));server.verify();}
    @Test void invalidSuccessfulShapeCannotMasqueradeAsAModel(){server.expect(requestTo("http://ml-service:8000/train")).andRespond(withSuccess("[]",MediaType.APPLICATION_JSON));assertEquals(502,assertThrows(ResponseStatusException.class,()->client.train(mapper.createObjectNode())).getStatusCode().value());server.verify();}
    @Test void busyAndMissingModelRemainActionable(){server.expect(requestTo("http://ml-service:8000/backtest")).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));assertEquals(503,assertThrows(ResponseStatusException.class,()->client.backtest(mapper.createObjectNode())).getStatusCode().value());server.verify();}
}
