package com.stockvision.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.quant.QuantResearchService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * Opt-in integration against a real 20B API/Worker on an isolated loopback stack. It is skipped
 * unless {@code -Dresearch.live.url=...} is supplied, so the regular suite stays hermetic.
 */
class ResearchJobs20BIntegrationTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void submitsFrozenInputAndReadsResultAndEventsFromRealResearchService() throws Exception {
        String url = System.getProperty("research.live.url", "");
        Assumptions.assumeTrue(!url.isBlank(), "Set -Dresearch.live.url to run the 20B integration.");
        String token = System.getProperty("research.live.token", "local-test-token-20c");
        Path fixturePath = Path.of(System.getProperty("research.live.fixture", "quant/tests/fixtures/btc-usdt-swap-4h-300.json"));
        if (!Files.isReadable(fixturePath)) fixturePath = Path.of("..").resolve(fixturePath);

        ResearchProperties properties = new ResearchProperties();
        properties.setApiUrl(url);
        properties.setApiToken(token);
        properties.setJobsEnabled(true);
        properties.setEventPollMs(200);
        properties.setEventHeartbeatMs(1_000);
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(2));
        factory.setReadTimeout(Duration.ofSeconds(15));
        RestClient rest = RestClient.builder().baseUrl(url).requestFactory(factory).build();
        ResearchApiClient client = new ResearchApiClient(rest, MAPPER, properties);

        ObjectNode input = (ObjectNode) MAPPER.readTree(Files.readString(fixturePath)).path("payload").deepCopy();
        QuantResearchService quant = mock(QuantResearchService.class);
        when(quant.frozenInput(anyString(), anyString())).thenReturn(input);
        when(quant.frozenInput(anyString(), anyString(), any())).thenReturn(input);
        MarketStateSettings settings = mock(MarketStateSettings.class);
        when(settings.isEnabled(anyString())).thenReturn(true);
        ResearchJobService service = new ResearchJobService(properties, client, quant, settings, MAPPER);
        ResearchPrincipal actor = new ResearchPrincipal("operator-20c", "account-20c");

        String key = "it-20c-" + UUID.randomUUID();
        ObjectNode request = MAPPER.createObjectNode().put("jobType", "MARKET_STATE_4H")
                .put("instId", "BTC-USDT-SWAP").put("bar", "4H").put("idempotencyKey", key);
        JsonNode submitted = service.submit(actor, request, key);
        String jobId = submitted.path("jobId").asText();
        assertFalse(jobId.isBlank());
        assertEquals("MARKET_STATE_4H", submitted.path("jobType").asText());
        assertTrue(submitted.path("inputDigest").asText().startsWith("sha256:"));

        JsonNode reused = service.submit(actor, request, key);
        assertEquals(jobId, reused.path("jobId").asText());
        assertTrue(reused.path("reused").asBoolean());

        JsonNode detail = null;
        long deadline = System.currentTimeMillis() + 90_000;
        while (System.currentTimeMillis() < deadline) {
            detail = service.detail(actor, jobId);
            if (detail.path("terminal").asBoolean()) break;
            Thread.sleep(250);
        }
        assertNotNull(detail);
        assertTrue(detail.path("terminal").asBoolean(), "job did not reach a terminal state: " + detail);
        assertEquals("SUCCEEDED", detail.path("status").asText(), detail.toString());
        assertTrue(detail.path("result").isObject(), "terminal job must expose a result: " + detail);
        assertTrue(detail.path("inputDigest").asText().startsWith("sha256:"));

        JsonNode batch = service.events(actor, jobId, 0, 200);
        assertTrue(batch.path("events").isArray());
        assertTrue(batch.path("events").size() >= 3, "expected at least queued/started/terminal events");
        long previous = 0;
        for (JsonNode event : batch.path("events")) {
            long sequence = event.path("sequence").asLong();
            assertTrue(sequence > previous, "event sequences must be strictly increasing");
            previous = sequence;
        }
        assertEquals(previous, batch.path("lastSequence").asLong());
        assertTrue(batch.path("terminal").asBoolean());

        var other = new ResearchPrincipal("another-operator", "other-account");
        var denied = org.junit.jupiter.api.Assertions.assertThrows(
                org.springframework.web.server.ResponseStatusException.class, () -> service.detail(other, jobId));
        assertEquals(403, denied.getStatusCode().value());
    }

    @Test
    void scheduledTriggerSubmitsOncePerCloseAndReusesTheExistingJob() throws Exception {
        String url = System.getProperty("research.live.url", "");
        Assumptions.assumeTrue(!url.isBlank(), "Set -Dresearch.live.url to run the 20B integration.");
        String token = System.getProperty("research.live.token", "local-test-token-20c");
        Path fixturePath = Path.of(System.getProperty("research.live.fixture", "quant/tests/fixtures/btc-usdt-swap-4h-300.json"));
        if (!Files.isReadable(fixturePath)) fixturePath = Path.of("..").resolve(fixturePath);

        ResearchProperties properties = new ResearchProperties();
        properties.setApiUrl(url);
        properties.setApiToken(token);
        properties.setJobsEnabled(true);
        properties.setScheduleEnabled(true);
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(2));
        factory.setReadTimeout(Duration.ofSeconds(15));
        RestClient rest = RestClient.builder().baseUrl(url).requestFactory(factory).build();
        ResearchApiClient client = new ResearchApiClient(rest, MAPPER, properties);
        ObjectNode input = (ObjectNode) MAPPER.readTree(Files.readString(fixturePath)).path("payload").deepCopy();
        QuantResearchService quant = mock(QuantResearchService.class);
        when(quant.frozenInput(anyString(), anyString())).thenReturn(input);
        MarketStateSettings settings = mock(MarketStateSettings.class);
        when(settings.isEnabled(anyString())).thenAnswer(invocation -> "BTC-USDT-SWAP".equals(invocation.getArgument(0)));
        ResearchJobService service = new ResearchJobService(properties, client, quant, settings, MAPPER);
        ResearchPrincipal actor = new ResearchPrincipal("operator-20c", "account-20c");

        Instant now = Instant.parse("2026-12-18T08:02:00Z");
        var first = service.triggerScheduled(now);
        assertEquals(4, first.size());
        var btc = first.stream().filter(item -> "BTC-USDT-SWAP".equals(item.instId())).findFirst().orElseThrow();
        assertTrue(java.util.Set.of("SUBMITTED", "REUSED").contains(btc.action()), btc.toString());
        assertNotNull(btc.job());
        String jobId = btc.job().path("jobId").asText();
        for (var item : first) {
            if (!"BTC-USDT-SWAP".equals(item.instId())) assertEquals("SKIPPED", item.action(), item.toString());
        }

        var second = service.triggerScheduled(now);
        var repeated = second.stream().filter(item -> "BTC-USDT-SWAP".equals(item.instId())).findFirst().orElseThrow();
        assertEquals("REUSED", repeated.action(), repeated.toString());
        assertEquals(jobId, repeated.job().path("jobId").asText());

        String key = ResearchJobService.scheduledKey("BTC-USDT-SWAP", ResearchJobService.latestClosedAtMillis(now));
        assertEquals(1, service.list(actor, key, 10).path("count").asInt(), "natural close key must keep one job");

        JsonNode detail = null;
        long deadline = System.currentTimeMillis() + 90_000;
        while (System.currentTimeMillis() < deadline) {
            detail = service.detail(actor, jobId);
            if (detail.path("terminal").asBoolean()) break;
            Thread.sleep(250);
        }
        assertNotNull(detail);
        assertEquals("SUCCEEDED", detail.path("status").asText(), String.valueOf(detail));
        assertTrue(detail.path("result").isObject());
    }
}
