package com.stockvision.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.quant.QuantResearchService;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

/** 20C requirement: an ambiguous submit timeout is recovered by idempotency key, never replayed. */
class ResearchJobTimeoutRecoveryTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String KEY = "web-key-timeout-12345678";
    private static final ResearchPrincipal ACTOR = new ResearchPrincipal("operator-20c", "account-20c");

    private ResearchApiClient client;
    private ResearchJobService service;
    private ObjectNode frozen;

    @BeforeEach
    void setUp() throws Exception {
        Path fixture = Path.of("quant/tests/fixtures/btc-usdt-swap-4h-300.json");
        if (!Files.isReadable(fixture)) fixture = Path.of("..").resolve(fixture);
        frozen = (ObjectNode) MAPPER.readTree(Files.readString(fixture)).path("payload").deepCopy();

        ResearchProperties properties = new ResearchProperties();
        properties.setApiUrl("http://127.0.0.1:18130");
        properties.setJobsEnabled(true);
        client = mock(ResearchApiClient.class);
        QuantResearchService quant = mock(QuantResearchService.class);
        when(quant.frozenInput(anyString(), anyString())).thenReturn(frozen);
        MarketStateSettings settings = mock(MarketStateSettings.class);
        when(settings.isEnabled(anyString())).thenReturn(true);
        service = new ResearchJobService(properties, client, quant, settings, MAPPER);
    }

    @Test
    void timeoutRecoversTheAcceptedJobByKeyWithoutReplayingTheSubmission() {
        when(client.list(eq(ACTOR.username()), eq(KEY), eq(20), isNull(), isNull(), isNull(), isNull()))
                .thenReturn(emptyList(), listWith(job("job-recovered")));
        when(client.submit(any())).thenThrow(new ResearchApiTimeoutException("read timed out", null));

        JsonNode result = service.submit(ACTOR, request(), KEY);

        assertEquals("job-recovered", result.path("jobId").asText());
        assertTrue(result.path("recovered").asBoolean());
        assertTrue(result.path("reused").asBoolean());
        verify(client, times(1)).submit(any());
        InOrder order = inOrder(client);
        order.verify(client).list(eq(ACTOR.username()), eq(KEY), eq(20), isNull(), isNull(), isNull(), isNull());
        order.verify(client).submit(any());
        order.verify(client).list(eq(ACTOR.username()), eq(KEY), eq(20), isNull(), isNull(), isNull(), isNull());
    }

    @Test
    void timeoutWithNoRecoverableJobReportsUnknownOutcomeAndNeverRetries() {
        when(client.list(eq(ACTOR.username()), eq(KEY), eq(20), isNull(), isNull(), isNull(), isNull()))
                .thenReturn(emptyList());
        when(client.submit(any())).thenThrow(new ResearchApiTimeoutException("read timed out", null));

        ResearchSubmissionUnknownException failure = assertThrows(ResearchSubmissionUnknownException.class,
                () -> service.submit(ACTOR, request(), KEY));

        assertEquals(KEY, failure.idempotencyKey());
        verify(client, times(1)).submit(any());
        verify(client, never()).cancel(anyString(), any());
    }

    @Test
    void unavailableServiceDoesNotPretendTheJobWasAccepted() {
        when(client.list(eq(ACTOR.username()), eq(KEY), eq(20), isNull(), isNull(), isNull(), isNull()))
                .thenReturn(emptyList());
        when(client.submit(any())).thenThrow(new ResearchApiUnavailableException("connection refused"));

        var failure = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> service.submit(ACTOR, request(), KEY));

        assertEquals(503, failure.getStatusCode().value());
        verify(client, times(1)).submit(any());
    }

    private ObjectNode request() {
        return MAPPER.createObjectNode().put("jobType", "MARKET_STATE_4H")
                .put("instId", "BTC-USDT-SWAP").put("bar", "4H").put("idempotencyKey", KEY);
    }

    private JsonNode emptyList() {
        ObjectNode list = MAPPER.createObjectNode();
        list.putArray("jobs");
        list.put("count", 0);
        return list;
    }

    private JsonNode listWith(JsonNode job) {
        ObjectNode list = MAPPER.createObjectNode();
        list.putArray("jobs").add(job);
        list.put("count", 1);
        return list;
    }

    private ObjectNode job(String jobId) {
        ObjectNode job = MAPPER.createObjectNode();
        job.put("jobId", jobId).put("taskType", "MARKET_STATE_4H").put("subject", ACTOR.username())
                .put("status", "QUEUED").put("idempotencyKey", KEY).put("inputDigest", "sha256:abc")
                .put("algorithmVersion", "market-state-4h-v1").put("createdAt", "2026-12-18T08:00:00Z")
                .put("progress", 0).put("attemptNo", 0).put("maxAttempts", 3);
        job.putObject("parameters").put("market", "BTC-USDT-SWAP").put("timeframe", "4H").put("candleCount", 300);
        return job;
    }
}
