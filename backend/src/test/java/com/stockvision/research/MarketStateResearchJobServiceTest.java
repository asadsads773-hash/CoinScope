package com.stockvision.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.quant.QuantResearchService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class MarketStateResearchJobServiceTest {
    private static final String BTC = "BTC-USDT-SWAP";
    private static final String XAU = "XAU-USDT-SWAP";
    private static final String QQQ = "QQQ-USDT-SWAP";
    private static final String SPY = "SPY-USDT-SWAP";
    private static final Instant NOW = Instant.parse("2026-12-18T11:53:17Z");
    private static final Instant CLOSED = Instant.parse("2026-12-18T08:00:00Z");
    private static final long CLOSED_MS = CLOSED.toEpochMilli();
    private static final ResearchPrincipal ALICE = new ResearchPrincipal("alice", "acct-alice");
    private static final ResearchPrincipal BOB = new ResearchPrincipal("bob", "acct-bob");

    private final ObjectMapper mapper = new ObjectMapper();
    private ResearchProperties properties;
    private ResearchApiClient client;
    private QuantResearchService quant;
    private MarketStateSettings settings;
    private Instant time;
    private ResearchJobService service;

    @BeforeEach
    void setUp() {
        time = NOW;
        properties = new ResearchProperties();
        properties.setApiUrl("http://127.0.0.1:8100");
        properties.setJobsEnabled(true);
        properties.setScheduleEnabled(true);
        properties.setCloseGraceMs(0);
        properties.setMaxListLimit(100);
        properties.setMaxEventsPerBatch(200);
        properties.setWorkerStaleAfterMs(90_000);
        client = mock(ResearchApiClient.class);
        quant = mock(QuantResearchService.class);
        settings = mock(MarketStateSettings.class);
        when(settings.isEnabled(anyString())).thenReturn(true);
        List<MarketStateSettings.Setting> all = ResearchMarkets.ALL.stream()
                .map(market -> new MarketStateSettings.Setting(market, true, null, null)).toList();
        when(settings.settings()).thenReturn(all);
        for (String market : ResearchMarkets.ALL) {
            when(quant.frozenInput(market, "4H")).thenReturn(frozen(market));
            when(quant.frozenInput(market, "4H", CLOSED)).thenReturn(frozen(market, CLOSED.toString()));
        }
        when(client.list(nullable(String.class), nullable(String.class), anyInt(), nullable(String.class),
                nullable(String.class), nullable(String.class), nullable(String.class)))
                .thenReturn(mapper.createObjectNode().set("jobs", mapper.createArrayNode()));
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return time; }
        };
        service = new ResearchJobService(properties, client, quant, settings, mapper, clock);
    }

    @Test
    void submitFreezesAndSendsOnlyTheValidatedInputForTheChosenMarket() {
        when(client.submit(any())).thenReturn(submitResponse(rawJob("job-xau", XAU, "web-key-xau",
                "QUEUED", ALICE.username(), "API", null)));

        JsonNode job = service.submit(ALICE, submitBody(XAU, "web-key-xau", "MARKET_STATE_4H", "4H"), null);

        ArgumentCaptor<JsonNode> payload = ArgumentCaptor.forClass(JsonNode.class);
        verify(client).submit(payload.capture());
        JsonNode sent = payload.getValue();
        assertEquals("MARKET_STATE_4H", sent.path("taskType").asText());
        assertEquals("alice", sent.path("subject").asText());
        assertEquals("web-key-xau", sent.path("idempotencyKey").asText());
        assertEquals("market-state-4h-v1", sent.path("algorithmVersion").asText());
        assertEquals(XAU, sent.path("parameters").path("market").asText());
        assertEquals("4H", sent.path("parameters").path("timeframe").asText());
        assertEquals(300, sent.path("parameters").path("candleCount").asInt());
        assertFalse(sent.has("schedule"));
        assertEquals(XAU, sent.path("input").path("instId").asText());
        assertEquals(300, sent.path("input").path("candles").size());
        assertFalse(sent.path("input").has("dataSource"));
        assertFalse(sent.path("input").has("dataRange"));
        assertTrue(sent.path("input").path("pairedInstId").isNull());
        assertEquals(9, sent.path("input").size());
        verify(quant, never()).research(anyString(), anyString());

        assertEquals("job-xau", job.path("jobId").asText());
        assertEquals("MARKET_STATE_4H", job.path("jobType").asText());
        assertEquals(XAU, job.path("instId").asText());
        assertEquals("4H", job.path("bar").asText());
        assertEquals("XAU", job.path("marketCode").asText());
        assertEquals("QUEUED", job.path("status").asText());
        assertEquals("sha256:" + "a".repeat(64), job.path("inputDigest").asText());
        assertEquals("market-state-4h-v1", job.path("algorithmVersion").asText());
        assertEquals("2026-11-18T00:00:00Z", job.path("dataRange").path("start").asText());
        assertFalse(job.path("reused").asBoolean());
    }

    @Test
    void legacyBtcPilotTypeRemainsAcceptedButCannotBeUsedForOtherMarkets() {
        when(client.submit(any())).thenReturn(submitResponse(rawJob("job-btc", BTC, "legacy-key-btc",
                "QUEUED", ALICE.username(), "API", null)));
        JsonNode btc = service.submit(ALICE, submitBody(BTC, "legacy-key-btc", "BTC_MARKET_STATE_4H", "4H"), null);
        assertEquals("MARKET_STATE_4H", btc.path("jobType").asText());
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.submit(ALICE,
                submitBody(XAU, "legacy-key-xau", "BTC_MARKET_STATE_4H", "4H"), null)).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.submit(ALICE,
                submitBody("ETH-USDT-SWAP", "eth-key-123456", "MARKET_STATE_4H", "4H"), null)).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.submit(ALICE,
                submitBody(XAU, "bar-key-123456", "MARKET_STATE_4H", "15m"), null)).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> {
            ObjectNode body = submitBody(XAU, "param-key-123456", "MARKET_STATE_4H", "4H");
            ((ObjectNode) body.get("parameters")).put("market", BTC);
            service.submit(ALICE, body, null);
        }).getStatusCode().value());
    }

    @Test
    void disabledMarketRejectsSubmissionWithoutTouchingUpstream() {
        when(settings.isEnabled(XAU)).thenReturn(false);
        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.submit(ALICE, submitBody(XAU, "disabled-key", "MARKET_STATE_4H", "4H"), null));
        assertEquals(409, error.getStatusCode().value());
        verify(quant, never()).frozenInput(eq(XAU), anyString());
        verify(client, never()).submit(any());
    }

    @Test
    void repeatedIdempotencyKeyReturnsTheExistingJobWithoutRefreezing() {
        ObjectNode existing = rawJob("job-btc", BTC, "same-key-123456", "RUNNING", ALICE.username(), "API", null);
        existing.put("progress", 40);
        existing.put("attemptNo", 1);
        when(client.list(eq(ALICE.username()), eq("same-key-123456"), anyInt(), nullable(String.class),
                nullable(String.class), nullable(String.class), nullable(String.class)))
                .thenReturn(mapper.createObjectNode().set("jobs", mapper.createArrayNode().add(existing)));

        JsonNode replay = service.submit(ALICE, submitBody(BTC, "same-key-123456", "MARKET_STATE_4H", "4H"), null);

        assertTrue(replay.path("reused").asBoolean());
        assertEquals("job-btc", replay.path("jobId").asText());
        assertEquals("RUNNING", replay.path("status").asText());
        assertEquals(40, replay.path("progress").asInt());
        verify(quant, never()).frozenInput(anyString(), anyString());
        verify(client, never()).submit(any());
    }

    @Test
    void detailMapsPersistedResultEvidenceAndFailureReason() {
        ObjectNode succeeded = rawJob("job-qqq", QQQ, "detail-key", "SUCCEEDED", ALICE.username(), "SCHEDULE",
                map("market", QQQ, "timeframe", "4H", "closeAt", CLOSED.toString()));
        succeeded.put("progress", 100);
        succeeded.put("finishedAt", NOW.toString());
        when(client.job("job-qqq", ALICE.username())).thenReturn(succeeded);
        when(client.result("job-qqq", ALICE.username())).thenReturn(resultEnvelope("SUCCEEDED"));

        JsonNode detail = service.detail(ALICE, "job-qqq");

        assertEquals("SUCCEEDED", detail.path("status").asText());
        assertEquals(CLOSED.toString(), detail.path("closeAt").asText());
        assertEquals("range", detail.path("result").path("output").path("marketState").path("state").asText());
        assertEquals("2026-12-18T04:00:00Z",
                detail.path("dataRange").path("end").asText());
        assertEquals("sha256:" + "b".repeat(64), detail.path("result").path("inputDigest").asText());
        assertEquals("sha256:" + "c".repeat(64), detail.path("result").path("outputDigest").asText());
        assertTrue(detail.path("error").isNull());

        ObjectNode failed = rawJob("job-xau-failed", XAU, "failed-key", "FAILED", ALICE.username(), "SCHEDULE",
                map("market", XAU, "timeframe", "4H", "closeAt", CLOSED.toString()));
        failed.put("progress", 100);
        failed.put("finishedAt", NOW.toString());
        failed.put("lastErrorCode", "INPUT_REJECTED");
        failed.put("lastErrorMessage", "已收盘历史不足");
        when(client.job("job-xau-failed", ALICE.username())).thenReturn(failed);
        ObjectNode failureResult = mapper.createObjectNode().put("jobId", "job-xau-failed")
                .put("terminalStatus", "FAILED").put("errorCode", "INPUT_REJECTED")
                .put("errorMessage", "已收盘历史不足");
        failureResult.putNull("output");
        when(client.result("job-xau-failed", ALICE.username())).thenReturn(failureResult);

        JsonNode failure = service.detail(ALICE, "job-xau-failed");
        assertEquals("FAILED", failure.path("status").asText());
        assertEquals("INPUT_REJECTED", failure.path("error").path("code").asText());
        assertEquals("已收盘历史不足", failure.path("error").path("message").asText());
        assertTrue(failure.path("result").path("output").isNull());
        assertEquals("unknown", failure.path("result").path("output").path("marketState").path("state").asText("unknown"));
    }

    @Test
    void detailAndEventsEnforceOwnershipWhileScheduledMarketStateRecordsStayReadable() {
        ObjectNode bobJob = rawJob("job-bob", QQQ, "bob-key-123", "RUNNING", BOB.username(), "API", null);
        when(client.job("job-bob", ALICE.username())).thenReturn(bobJob);
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> service.detail(ALICE, "job-bob")).getStatusCode().value());
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> service.events(ALICE, "job-bob", 0, 10)).getStatusCode().value());
        when(client.cancel(eq("job-bob"), any())).thenReturn(mapper.createObjectNode()
                .put("jobId", "job-bob").put("status", "CANCELLED").put("cancelRequested", true));
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> service.cancel(ALICE, "job-bob", "web-user")).getStatusCode().value());

        ObjectNode scheduled = rawJob("job-scheduled", XAU, "scheduled-key", "RUNNING",
                ResearchPrincipal.scheduler().username(), "SCHEDULE",
                map("market", XAU, "timeframe", "4H", "closeAt", CLOSED.toString()));
        when(client.job("job-scheduled", ALICE.username())).thenReturn(scheduled);
        JsonNode detail = service.detail(ALICE, "job-scheduled");
        assertEquals(XAU, detail.path("instId").asText());
        assertEquals("SCHEDULE", detail.path("triggerKind").asText());
        when(client.events("job-scheduled", ALICE.username(), 0, 10)).thenReturn(eventsEnvelope("job-scheduled"));
        JsonNode events = service.events(ALICE, "job-scheduled", 0, 10);
        assertEquals(2, events.path("events").size());
        assertEquals(1, events.path("events").get(0).path("sequence").asLong());
        assertEquals("job_queued", events.path("events").get(0).path("type").asText());
        assertEquals("QUEUED", events.path("events").get(0).path("data").path("status").asText());
        assertEquals(2, events.path("events").get(1).path("sequence").asLong());
        assertEquals("attempt_started", events.path("events").get(1).path("type").asText());
        assertEquals("RUNNING", events.path("events").get(1).path("data").path("status").asText());
        assertEquals("job-scheduled", events.path("jobId").asText());
        assertEquals(2, events.path("lastSequence").asLong());
    }

    @Test
    void cancelSendsPythonSubjectAndMapsAcceptedResponse() {
        ObjectNode running = rawJob("job-cancel", SPY, "cancel-key", "RUNNING", ALICE.username(), "API", null);
        when(client.job("job-cancel", ALICE.username())).thenReturn(running);
        when(client.cancel(eq("job-cancel"), any())).thenReturn(mapper.createObjectNode()
                .put("jobId", "job-cancel").put("status", "RUNNING").put("cancelRequested", true));

        JsonNode cancelled = service.cancel(ALICE, "job-cancel", "operator stop");

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(client).cancel(eq("job-cancel"), request.capture());
        assertEquals("alice", request.getValue().path("subject").asText());
        assertEquals("alice", request.getValue().path("requestedBy").asText());
        assertEquals("job-cancel", cancelled.path("jobId").asText());
        assertTrue(cancelled.path("accepted").asBoolean());
        assertEquals("CANCEL_REQUESTED", cancelled.path("status").asText());
        assertTrue(cancelled.path("cancelRequested").asBoolean());
        assertEquals(NOW.toString(), cancelled.path("at").asText());
    }

    @Test
    void listMergesOwnAndScheduledRecordsAndPassesMarketAndTimeFilters() {
        ObjectNode own = rawJob("job-own", BTC, "own-key-123", "SUCCEEDED", ALICE.username(), "API", null);
        ObjectNode scheduled = rawJob("job-scheduled", QQQ, "scheduled-key", "SUCCEEDED",
                ResearchPrincipal.scheduler().username(), "SCHEDULE",
                map("market", QQQ, "timeframe", "4H", "closeAt", CLOSED.toString()));
        when(client.list(eq(ALICE.username()), nullable(String.class), anyInt(), eq(QQQ), eq("4H"),
                eq("2026-12-17T00:00:00Z"), eq("2026-12-18T12:00:00Z")))
                .thenReturn(mapper.createObjectNode().set("jobs", mapper.createArrayNode().add(own)));
        when(client.list(eq(ResearchPrincipal.scheduler().username()), nullable(String.class), anyInt(), eq(QQQ),
                eq("4H"), eq("2026-12-17T00:00:00Z"), eq("2026-12-18T12:00:00Z")))
                .thenReturn(mapper.createObjectNode().set("jobs", mapper.createArrayNode().add(scheduled)));

        JsonNode list = service.list(ALICE, null, 10, QQQ, "4H",
                "2026-12-17T00:00:00Z", "2026-12-18T12:00:00Z");

        assertEquals(2, list.path("count").asInt());
        assertTrue(list.path("jobs").toString().contains("job-own"));
        assertTrue(list.path("jobs").toString().contains("job-scheduled"));
        verify(client).list(eq(ALICE.username()), nullable(String.class), eq(10), eq(QQQ), eq("4H"),
                eq("2026-12-17T00:00:00Z"), eq("2026-12-18T12:00:00Z"));
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> service.list(ALICE, null, 10, "ETH-USDT-SWAP", null, null, null)).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> service.list(ALICE, null, 10, BTC, "15m", null, null)).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> service.list(ALICE, null, 10, BTC, "4H", "2026-12-18T00:00:00Z", "2026-12-17T00:00:00Z"))
                .getStatusCode().value());
    }

    @Test
    void scheduledTickSubmitsAllFourMarketsWithDistinctCloseKeys() {
        List<JsonNode> submitted = new ArrayList<>();
        when(client.submit(any())).thenAnswer(invocation -> {
            JsonNode payload = invocation.getArgument(0);
            submitted.add(payload);
            String market = payload.path("parameters").path("market").asText();
            return submitResponse(rawJob("job-" + market, market, payload.path("idempotencyKey").asText(),
                    "QUEUED", ResearchPrincipal.scheduler().username(), "SCHEDULE",
                    map("market", market, "timeframe", "4H", "closeAt", CLOSED.toString())));
        });

        List<ResearchJobService.ScheduledTrigger> triggers = service.triggerScheduled(NOW);

        assertEquals(4, triggers.size());
        assertEquals(4, submitted.size());
        assertEquals(ResearchMarkets.ALL, triggers.stream().map(ResearchJobService.ScheduledTrigger::instId).toList());
        assertTrue(triggers.stream().allMatch(trigger -> "SUBMITTED".equals(trigger.action())));
        assertEquals(4, submitted.stream().map(payload -> payload.path("idempotencyKey").asText()).distinct().count());
        for (JsonNode payload : submitted) {
            String market = payload.path("parameters").path("market").asText();
            assertEquals("SCHEDULE", "SCHEDULE");
            assertEquals(CLOSED.toString(), payload.path("schedule").path("closeAt").asText());
            assertEquals(CLOSED.toString(), payload.path("input").path("observedAt").asText());
            assertTrue(payload.path("idempotencyKey").asText()
                    .equals(ResearchJobService.scheduledKey(market, CLOSED_MS)));
            assertEquals(market, payload.path("schedule").path("market").asText());
            assertEquals("4H", payload.path("schedule").path("timeframe").asText());
        }
        verify(client, times(4)).submit(any());
        verify(quant, times(4)).frozenInput(anyString(), eq("4H"), eq(CLOSED));
    }

    @Test
    void oneMarketFailureOrDisableDoesNotBlockTheOtherMarkets() {
        when(quant.frozenInput(eq(XAU), eq("4H"), eq(CLOSED)))
                .thenThrow(new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "最近已收盘 K 线尚未同步"));
        when(settings.isEnabled(QQQ)).thenReturn(false);
        when(client.submit(any())).thenAnswer(invocation -> {
            JsonNode payload = invocation.getArgument(0);
            String market = payload.path("parameters").path("market").asText();
            return submitResponse(rawJob("job-" + market, market, payload.path("idempotencyKey").asText(),
                    "QUEUED", ResearchPrincipal.scheduler().username(), "SCHEDULE",
                    map("market", market, "timeframe", "4H", "closeAt", CLOSED.toString())));
        });

        List<ResearchJobService.ScheduledTrigger> triggers = service.triggerScheduled(NOW);

        assertEquals(4, triggers.size());
        Map<String, String> actions = new java.util.LinkedHashMap<>();
        for (ResearchJobService.ScheduledTrigger trigger : triggers) actions.put(trigger.instId(), trigger.action());
        assertEquals("SUBMITTED", actions.get(BTC));
        assertEquals("PENDING", actions.get(XAU));
        assertEquals("SKIPPED", actions.get(QQQ));
        assertEquals("SUBMITTED", actions.get(SPY));
        assertTrue(triggers.stream().filter(trigger -> trigger.instId().equals(XAU)).findFirst().orElseThrow()
                .error().contains("尚未同步"));
        assertEquals(2, submittedCount(2));
    }

    private int submittedCount(int expected) {
        ArgumentCaptor<JsonNode> payload = ArgumentCaptor.forClass(JsonNode.class);
        verify(client, times(expected)).submit(payload.capture());
        return payload.getAllValues().size();
    }

    @Test
    void restartReusesExistingCloseKeysWithoutDuplicateSubmission() {
        ObjectNode existing = rawJob("job-existing-xau", XAU,
                ResearchJobService.scheduledKey(XAU, CLOSED_MS), "QUEUED",
                ResearchPrincipal.scheduler().username(), "SCHEDULE",
                map("market", XAU, "timeframe", "4H", "closeAt", CLOSED.toString()));
        when(client.list(eq(ResearchPrincipal.scheduler().username()),
                eq(ResearchJobService.scheduledKey(XAU, CLOSED_MS)), anyInt(), nullable(String.class),
                nullable(String.class), nullable(String.class), nullable(String.class)))
                .thenReturn(mapper.createObjectNode().set("jobs", mapper.createArrayNode().add(existing)));
        when(client.submit(any())).thenAnswer(invocation -> {
            JsonNode payload = invocation.getArgument(0);
            String market = payload.path("parameters").path("market").asText();
            return submitResponse(rawJob("job-" + market, market, payload.path("idempotencyKey").asText(),
                    "QUEUED", ResearchPrincipal.scheduler().username(), "SCHEDULE",
                    map("market", market, "timeframe", "4H", "closeAt", CLOSED.toString())));
        });

        List<ResearchJobService.ScheduledTrigger> triggers = service.triggerScheduled(NOW);

        assertEquals(4, triggers.size());
        ResearchJobService.ScheduledTrigger xau = triggers.stream()
                .filter(trigger -> trigger.instId().equals(XAU)).findFirst().orElseThrow();
        assertEquals("REUSED", xau.action());
        assertEquals("job-existing-xau", xau.job().path("jobId").asText());
        assertEquals(3, submittedCount(3));
        verify(client, never()).submit(org.mockito.ArgumentMatchers.argThat(payload ->
                payload != null && payload.path("parameters").path("market").asText().equals(XAU)));
    }

    @Test
    void graceWindowAndCloseBoundaryUseTheLatestClosedFourHourBar() {
        assertEquals(CLOSED_MS, ResearchJobService.latestClosedAtMillis(NOW));
        time = Instant.parse("2026-12-18T08:00:10Z");
        properties.setCloseGraceMs(30_000);
        assertTrue(service.triggerScheduled(Instant.parse("2026-12-18T08:00:10Z")).isEmpty());
    }

    @Test
    void statusAndPerMarketSettingPayloadStayBoundedAndReadOnly() {
        when(client.status()).thenReturn(mapper.createObjectNode()
                .put("serviceVersion", "v12-20b-1").put("queueLength", 2)
                .put("oldestWaitingSeconds", 37).put("workerHeartbeatAt", NOW.minusSeconds(12).toString())
                .put("workerState", "ACTIVE").put("intakeEnabled", true).put("claimEnabled", true)
                .put("claimState", "OPEN").put("queueState", "READY").put("executableQueueLength", 2)
                .put("workerHeartbeatState", "FRESH")
                .put("lastSuccessAt", NOW.minusSeconds(60).toString()));

        ObjectNode status = service.serviceStatus();
        assertEquals("v12-20b-1", status.path("service").path("version").asText());
        assertEquals(2, status.path("service").path("queueLength").asInt());
        assertEquals(37, status.path("service").path("oldestWaitingSeconds").asInt());
        assertEquals(12, status.path("service").path("workerHeartbeatAgeSeconds").asInt());
        assertTrue(status.path("service").path("workerHealthy").asBoolean());
        assertTrue(status.path("service").path("intakeEnabled").asBoolean());
        assertTrue(status.path("service").path("claimEnabled").asBoolean());
        assertEquals("OPEN", status.path("service").path("claimState").asText());
        assertEquals("READY", status.path("service").path("queueState").asText());
        assertEquals("FRESH", status.path("service").path("workerHeartbeatState").asText());
        assertEquals(2, status.path("service").path("executableQueueLength").asInt());
        assertTrue(status.path("service").path("workerHeartbeatValid").asBoolean());
        assertFalse(status.path("service").path("workerClockSkew").asBoolean());
        assertEquals("ACTIVE", status.path("service").path("workerState").asText());

        JsonNode listed = service.settings();
        assertEquals(4, listed.path("markets").size());
        assertEquals("XAU-USDT-SWAP", listed.path("markets").get(1).path("instId").asText());
        when(settings.setEnabled(eq(XAU), eq(false), eq("alice"), eq(NOW))).thenReturn(
                new MarketStateSettings.Setting(XAU, false, "alice", NOW));
        when(settings.settings()).thenReturn(List.of(
                new MarketStateSettings.Setting(BTC, true, null, null),
                new MarketStateSettings.Setting(XAU, false, "alice", NOW),
                new MarketStateSettings.Setting(QQQ, true, null, null),
                new MarketStateSettings.Setting(SPY, true, null, null)));
        JsonNode updated = service.setMarketEnabled(ALICE, "xau-usdt-swap", false);
        assertFalse(updated.path("markets").get(1).path("enabled").asBoolean());
        assertEquals("alice", updated.path("markets").get(1).path("updatedBy").asText());
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> service.setMarketEnabled(ALICE, "ETH-USDT-SWAP", true)).getStatusCode().value());
    }

    @Test
    void statusSeparatesPausedClaimsFromFreshHeartbeatAndRejectsFutureClock() {
        when(client.status()).thenReturn(mapper.createObjectNode()
                .put("serviceVersion", "v12-20b-1").put("queueLength", 1)
                .put("oldestWaitingSeconds", 5).put("workerHeartbeatAt", NOW.minusSeconds(3).toString())
                .put("workerState", "ACTIVE").put("intakeEnabled", true).put("claimEnabled", false));
        ObjectNode paused = service.serviceStatus();
        assertFalse(paused.path("service").path("claimEnabled").asBoolean(true));
        assertTrue(paused.path("service").path("workerHeartbeatValid").asBoolean());
        assertFalse(paused.path("service").path("workerHealthy").asBoolean());

        when(client.status()).thenReturn(mapper.createObjectNode()
                .put("serviceVersion", "v12-20b-1").put("queueLength", 0)
                .put("oldestWaitingSeconds", 0).put("workerHeartbeatAt", NOW.plusSeconds(60).toString())
                .put("workerState", "ACTIVE").put("intakeEnabled", true).put("claimEnabled", true));
        ObjectNode future = service.serviceStatus();
        assertTrue(future.path("service").path("workerClockSkew").asBoolean());
        assertFalse(future.path("service").path("workerHeartbeatValid").asBoolean());
        assertFalse(future.path("service").path("workerHealthy").asBoolean());
        assertTrue(future.path("service").path("workerHeartbeatAgeSeconds").isNull());
    }

    @Test
    void idempotencyLookupSkipsUnrelatedRowsAndRecoversOnlyTheExactKey() {
        ObjectNode unrelated = rawJob("job-other", XAU, "other-key-123", "RUNNING", ALICE.username(), "API", null);
        ObjectNode exact = rawJob("job-btc-exact", BTC, "exact-key-123456", "RUNNING", ALICE.username(), "API", null);
        when(client.list(eq(ALICE.username()), eq("exact-key-123456"), anyInt(), nullable(String.class),
                nullable(String.class), nullable(String.class), nullable(String.class)))
                .thenReturn(mapper.createObjectNode().set("jobs", mapper.createArrayNode().add(unrelated).add(exact)));

        JsonNode recovered = service.submit(ALICE,
                submitBody(BTC, "exact-key-123456", "MARKET_STATE_4H", "4H"), null);

        assertTrue(recovered.path("reused").asBoolean());
        assertEquals("job-btc-exact", recovered.path("jobId").asText());
        verify(client, never()).submit(any());
    }

    @Test
    void reusedKeyMustMatchTheFullFixedParameterCombination() {
        ObjectNode mismatched = rawJob("job-wrong-params", BTC, "param-context-key", "RUNNING",
                ALICE.username(), "API", null);
        ((ObjectNode) mismatched.path("parameters")).put("candleCount", 299);
        when(client.list(eq(ALICE.username()), eq("param-context-key"), anyInt(), nullable(String.class),
                nullable(String.class), nullable(String.class), nullable(String.class)))
                .thenReturn(mapper.createObjectNode().set("jobs", mapper.createArrayNode().add(mismatched)));

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.submit(ALICE,
                        submitBody(BTC, "param-context-key", "MARKET_STATE_4H", "4H"), null));

        assertEquals(409, error.getStatusCode().value());
        assertTrue(error.getReason().contains("参数"));
        verify(client, never()).submit(any());
    }

    @Test
    void transientHistoryFailureStaysPendingAndDisabledMarketStillReusesAnExistingJob() {
        when(quant.frozenInput(eq(BTC), eq("4H"), eq(CLOSED)))
                .thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "历史行情暂不可用"));
        ResearchJobService.ScheduledTrigger pending = service.triggerScheduledAt(BTC, CLOSED, NOW);
        assertEquals("PENDING", pending.action());

        when(settings.isEnabled(BTC)).thenReturn(false);
        ObjectNode existing = rawJob("job-existing-disabled", BTC,
                ResearchJobService.scheduledKey(BTC, CLOSED_MS), "QUEUED",
                ResearchPrincipal.scheduler().username(), "SCHEDULE",
                map("market", BTC, "timeframe", "4H", "closeAt", CLOSED.toString()));
        when(client.list(eq(ResearchPrincipal.scheduler().username()),
                eq(ResearchJobService.scheduledKey(BTC, CLOSED_MS)), anyInt(), nullable(String.class),
                nullable(String.class), nullable(String.class), nullable(String.class)))
                .thenReturn(mapper.createObjectNode().set("jobs", mapper.createArrayNode().add(existing)));

        ResearchJobService.ScheduledTrigger reused = service.triggerScheduledAt(BTC, CLOSED, NOW);
        assertEquals("REUSED", reused.action());
        assertEquals("job-existing-disabled", reused.job().path("jobId").asText());
    }

    private ObjectNode submitBody(String market, String key, String jobType, String bar) {
        ObjectNode body = mapper.createObjectNode();
        body.put("jobType", jobType).put("instId", market).put("bar", bar).put("idempotencyKey", key);
        body.putObject("parameters");
        return body;
    }

    private ObjectNode rawJob(String jobId, String market, String key, String status, String subject,
            String trigger, Map<String, String> schedule) {
        ObjectNode job = mapper.createObjectNode();
        job.put("jobId", jobId);
        job.put("taskType", "MARKET_STATE_4H");
        job.put("subject", subject);
        job.put("idempotencyKey", key);
        job.put("inputDigest", "sha256:" + "a".repeat(64));
        job.put("algorithmVersion", "market-state-4h-v1");
        job.putObject("parameters").put("market", market).put("timeframe", "4H").put("candleCount", 300);
        job.put("triggerKind", trigger);
        if (schedule != null) {
            ObjectNode node = job.putObject("schedule");
            schedule.forEach(node::put);
        } else {
            job.putNull("schedule");
        }
        job.put("status", status);
        job.put("progress", 0);
        job.put("attemptNo", 0);
        job.put("maxAttempts", 3);
        job.putNull("cancelRequestedAt");
        job.putNull("lastErrorCode");
        job.putNull("lastErrorMessage");
        job.put("createdAt", "2026-12-18T11:53:17+00:00");
        job.putNull("finishedAt");
        return job;
    }

    private ObjectNode submitResponse(ObjectNode job) {
        ObjectNode response = mapper.createObjectNode();
        response.put("jobId", job.path("jobId").asText());
        response.put("status", job.path("status").asText());
        response.put("deduplicated", false);
        response.set("job", job);
        return response;
    }

    private ObjectNode resultEnvelope(String terminal) {
        ObjectNode result = mapper.createObjectNode();
        result.put("jobId", "job-qqq");
        result.put("terminalStatus", terminal);
        result.put("attemptNo", 1);
        result.put("inputDigest", "sha256:" + "b".repeat(64));
        result.put("algorithmVersion", "market-state-4h-v1");
        result.putObject("dataQuality").put("market", QQQ).put("state", "range");
        ObjectNode output = result.putObject("output");
        output.put("instId", QQQ).put("bar", "4H").put("executionMode", "research");
        ObjectNode state = output.putObject("marketState");
        state.put("market", QQQ).put("timeframe", "4H")
                .put("state", "range").put("unknown", false).put("cutoff", CLOSED.toString());
        state.putObject("dataRange").put("start", "2026-11-18T00:00:00Z")
                .put("end", "2026-12-18T04:00:00Z");
        state.putObject("effectiveSamples").put("closedCandles", 300)
                .put("requiredCandles", 300).put("warmupCandles", 120).put("pairedCandles", 0)
                .put("pairing", "unsupported");
        state.putObject("evidence").put("adx", 7.33);
        state.putObject("dataQuality").put("candles", "ready");
        result.put("outputDigest", "sha256:" + "c".repeat(64));
        result.putNull("errorCode");
        result.putNull("errorMessage");
        result.put("createdAt", NOW.toString());
        return result;
    }

    private ObjectNode eventsEnvelope(String jobId) {
        ObjectNode response = mapper.createObjectNode().put("jobId", jobId).put("terminal", false).put("nextAfter", 2);
        ArrayNode events = response.putArray("events");
        ObjectNode first = events.addObject().put("seq", 1).put("eventType", "job_queued").put("progress", 0)
                .put("createdAt", NOW.toString());
        first.putObject("payload").put("taskType", "MARKET_STATE_4H").put("inputDigest", "sha256:" + "a".repeat(64));
        ObjectNode second = events.addObject().put("seq", 2).put("eventType", "attempt_started").put("progress", 20)
                .put("createdAt", NOW.toString());
        second.putObject("payload").put("attemptNo", 1);
        return response;
    }

    private ObjectNode frozen(String market) {
        return frozen(market, NOW.toString());
    }

    private ObjectNode frozen(String market, String observedAt) {
        Instant last = Instant.parse("2026-12-18T04:00:00Z");
        ObjectNode root = mapper.createObjectNode();
        root.put("instId", market).put("bar", "4H").put("observedAt", observedAt);
        if (BTC.equals(market)) root.put("pairedInstId", "ETH-USDT-SWAP"); else root.putNull("pairedInstId");
        ArrayNode candles = root.putArray("candles");
        for (int index = 0; index < 300; index++) {
            Instant at = last.minusSeconds(4L * 3600L * (299 - index));
            candles.addObject().put("datetime", at.toString()).put("open", 100 + index).put("high", 101 + index)
                    .put("low", 99 + index).put("close", 100 + index).put("volume", 10).put("confirmed", true);
        }
        ArrayNode paired = root.putArray("pairedCandles");
        if (BTC.equals(market)) paired.addAll(candles);
        root.putNull("orderFlow");
        root.putNull("funding");
        ArrayNode checks = root.putArray("dataChecks");
        checks.addObject().put("key", "candles").put("status", "ready").put("detail", "300 根连续已收盘 4H K 线。");
        checks.addObject().put("key", "pairedCandles").put("status", BTC.equals(market) ? "ready" : "unsupported")
                .put("detail", "配对检查。");
        root.putObject("dataRange").put("start", "2026-11-18T00:00:00Z").put("end", "2026-12-18T04:00:00Z");
        root.put("dataSource", "database");
        return root;
    }

    private static Map<String, String> map(String key1, String value1, String key2, String value2,
            String key3, String value3) {
        return Map.of(key1, value1, key2, value2, key3, value3);
    }
}
