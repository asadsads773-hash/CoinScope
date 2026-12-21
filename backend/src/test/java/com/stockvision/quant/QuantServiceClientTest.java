package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

class QuantServiceClientTest {
    private MockRestServiceServer server;
    private QuantServiceClient client;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach void setUp() {
        var builder = RestClient.builder().baseUrl("http://quant.test");
        server = MockRestServiceServer.bindTo(builder).build();
        client = new QuantServiceClient(builder.build(), mapper);
    }

    @Test void loadsTemplateMetadataFromPythonRuntime() {
        server.expect(requestTo("http://quant.test/templates")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"templates\":[{\"id\":\"double-ma\"}]}", MediaType.APPLICATION_JSON));
        assertEquals("double-ma", client.templates().path("templates").get(0).path("id").asText());
        server.verify();
    }
    @Test void recoveryProbeIsReadOnlyAndRetainsMissingContext404() {
        String id="12345678-1234-4567-89ab-123456789abc";
        server.expect(requestTo("http://quant.test/live/sessions/"+id)).andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.NOT_FOUND).contentType(MediaType.APPLICATION_JSON).body("{\"detail\":\"上下文已失效\"}"));
        assertEquals(404,assertThrows(ResponseStatusException.class,()->client.liveState(id)).getStatusCode().value());server.verify();
    }
    @Test void unavailableRecoveryProbeCanBeRetriedWithoutInvokingEngine() {
        String id="12345678-1234-4567-89ab-123456789abc";
        server.expect(requestTo("http://quant.test/live/sessions/"+id)).andExpect(method(HttpMethod.GET)).andRespond(withServerError());
        assertThrows(com.stockvision.common.TransientReadException.class,()->client.liveState(id));server.verify();
    }

    @Test void backtestUsesBoundedUtf8JsonBodyWithExplicitLength() throws Exception {
        var payload = mapper.createObjectNode().put("templateId", "double-ma").put("description", "双均线策略");
        payload.putArray("candles").addObject().put("close", 100.25).put("confirmed", true);
        byte[] expectedBytes = mapper.writeValueAsBytes(payload);
        server.expect(requestTo("http://quant.test/backtests")).andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.CONTENT_TYPE, "application/json"))
                .andExpect(header(HttpHeaders.CONTENT_LENGTH, Integer.toString(expectedBytes.length)))
                .andExpect(content().bytes(expectedBytes))
                .andExpect(content().json(mapper.writeValueAsString(payload)))
                .andRespond(withSuccess("{\"runId\":\"bounded-json-test\"}", MediaType.APPLICATION_JSON));
        assertEquals("bounded-json-test", client.backtest(payload).path("runId").asText());
        server.verify();
    }

    @Test void researchBacktestUsesTheOptionalResearchClientAndFallsBackOnlyWhenAbsent() throws Exception {
        var payload = mapper.createObjectNode().put("templateId", "double-ma").put("instId", "BTC-USDT-SWAP");
        var researchBuilder = RestClient.builder().baseUrl("http://research.test");
        var researchServer = MockRestServiceServer.bindTo(researchBuilder).build();
        researchServer.expect(requestTo("http://research.test/backtests")).andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"templateId\":\"double-ma\"}", MediaType.APPLICATION_JSON));
        client.configureResearch(researchBuilder.build());
        assertEquals("double-ma", client.researchBacktest(payload).path("templateId").asText());
        researchServer.verify();
    }

    @Test void researchUsesIsolatedReadOnlyRouteWithNumericPayloadAndExplicitByteLength() throws Exception {
        var payload = mapper.createObjectNode().put("instId", "BTC-USDT-SWAP").put("bar", "15m");
        payload.putArray("candles").addObject().put("close", 60000).put("confirmed", true);
        payload.putArray("pairedCandles"); payload.putNull("orderFlow"); payload.putNull("funding");
        byte[] expectedBytes = mapper.writeValueAsBytes(payload);
        server.expect(requestTo("http://quant.test/research")).andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.CONTENT_LENGTH, Integer.toString(expectedBytes.length)))
                .andExpect(content().bytes(expectedBytes))
                .andRespond(withSuccess("{\"instId\":\"BTC-USDT-SWAP\",\"bar\":\"15m\"}", MediaType.APPLICATION_JSON));
        assertEquals("BTC-USDT-SWAP", client.research(payload).path("instId").asText()); server.verify();
    }

    @Test void networkFailureIsChinese503() {
        server.expect(requestTo("http://quant.test/templates")).andRespond(withException(new IOException("connection refused")));
        var error = assertThrows(ResponseStatusException.class, () -> client.templates());
        assertEquals(503, error.getStatusCode().value());
        assertTrue(error.getReason().contains("quant 服务已启动"));
    }

    @Test void robustnessUsesDedicatedReadOnlyRouteWithUtf8Length() throws Exception {
        var payload = mapper.createObjectNode().put("templateId", "tsmom").put("instId", "BTC-USDT-SWAP");
        payload.put("slippageBps", 2).put("unitVolume", 1);
        byte[] bytes = mapper.writeValueAsBytes(payload);
        server.expect(requestTo("http://quant.test/robustness")).andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.CONTENT_TYPE, "application/json"))
                .andExpect(header(HttpHeaders.CONTENT_LENGTH, Integer.toString(bytes.length)))
                .andExpect(content().bytes(bytes))
                .andRespond(withSuccess("{\"templateId\":\"tsmom\",\"instId\":\"BTC-USDT-SWAP\"}", MediaType.APPLICATION_JSON));
        assertEquals("tsmom", client.robustness(payload).path("templateId").asText());
        server.verify();
    }

    @Test void passesSafePythonValidationDetailToClient() {
        server.expect(requestTo("http://quant.test/backtests")).andExpect(method(HttpMethod.POST))
                .andExpect(content().json("{\"parameters\":{\"fast_window\":100,\"slow_window\":20}}"))
                .andRespond(withStatus(HttpStatus.UNPROCESSABLE_ENTITY).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"detail\":\"快均线窗口必须小于慢均线窗口。\"}"));
        var payload = mapper.createObjectNode();
        payload.putObject("parameters").put("fast_window", 100).put("slow_window", 20);
        var error = assertThrows(ResponseStatusException.class, () -> client.backtest(payload));
        assertEquals(422, error.getStatusCode().value());
        assertEquals("快均线窗口必须小于慢均线窗口。", error.getReason());
    }

    @Test void upstreamServerFaultDoesNotExposeInternalBody() {
        server.expect(requestTo("http://quant.test/backtests"))
                .andRespond(withServerError().body("Traceback private-path secret=value"));
        var error = assertThrows(ResponseStatusException.class, () -> client.backtest(mapper.createObjectNode()));
        assertEquals(503, error.getStatusCode().value());
        assertFalse(error.getReason().contains("secret"));
    }

    @Test void busyRuntimeRetains429AndChineseRetryDetail() {
        server.expect(requestTo("http://quant.test/backtests"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"detail\":\"已有回测任务运行中，请稍后重试。\"}"));
        var error = assertThrows(ResponseStatusException.class, () -> client.backtest(mapper.createObjectNode()));
        assertEquals(429, error.getStatusCode().value());
        assertEquals("已有回测任务运行中，请稍后重试。", error.getReason());
    }

    @Test void rejectsMalformedSuccessfulPayload() {
        server.expect(requestTo("http://quant.test/templates"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
        var error = assertThrows(ResponseStatusException.class, () -> client.templates());
        assertEquals(502, error.getStatusCode().value());
    }
}
