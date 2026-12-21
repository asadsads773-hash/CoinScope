package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.auth.AuthPrincipal;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

class QuantResearchJobServiceTest {
    private static final String CODE_DIGEST = "b".repeat(64);
    private static final Instant START = Instant.parse("2025-01-01T00:00:00Z");
    private static final long BAR_MS = 14_400_000L;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AuthPrincipal owner = new AuthPrincipal("operator", "account-owner");
    private JdbcTemplate jdbc;
    private QuantResearchJobRepository repository;
    private QuantResearchJobProperties properties;
    private QuantTradingService trading;
    private OKXDemoGateway market;
    private QuantResearchJobService service;

    @BeforeEach
    void setUp() throws Exception {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:research-job-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
                "sa", ""));
        new QuantResearchJobSchema(jdbc).initialize();
        repository = new QuantResearchJobRepository(jdbc);
        properties = new QuantResearchJobProperties();
        properties.setEnabled(true);
        properties.setBacktestEnabled(true);
        properties.setLeaseMs(60_000);
        trading = mock(QuantTradingService.class);
        market = mock(OKXDemoGateway.class);
        when(trading.templates()).thenReturn(catalog());
        when(market.instrument("BTC-USDT-SWAP")).thenReturn(swapSpec());
        when(trading.prepareResearchBacktest(any())).thenAnswer(invocation -> {
            QuantResearchBacktestRequest request = invocation.getArgument(0);
            return frozenPayload(request);
        });
        doAnswer(invocation -> {
            long start = invocation.getArgument(1);
            ArrayNode rows = mapper.createArrayNode();
            rows.addObject().put("time", start).put("rate", 0.0001);
            return rows;
        }).when(market).fundingHistory(eq("BTC-USDT-SWAP"), anyLong(), anyLong());
        doAnswer(invocation -> result(invocation.getArgument(0)))
                .when(trading).executeFrozenBacktest(any());
        service = new QuantResearchJobService(repository, properties, trading, market, mapper,
                Clock.fixed(Instant.parse("2026-12-18T00:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    void freezesPersistsReopensAndKeepsSameInputDeterministic() throws Exception {
        JsonNode first = service.submit(owner, submission("key-one", true));
        String firstId = first.path("jobId").asText();
        assertEquals("QUEUED", first.path("status").asText());
        assertEquals(200, first.path("startingBudget").decimalValue().intValue());
        assertEquals(64, first.path("inputDigest").asText().length());
        assertEquals(64, first.path("requestDigest").asText().length());
        assertEquals("1.0.0", first.path("strategyVersion").asText());
        assertEquals("research", first.path("executionMode").asText());
        assertEquals("0.01", first.path("input").path("size").asText());
        assertEquals("0.01", first.path("input").path("minSize").asText());
        assertEquals("research", first.path("input").path("executionMode").asText());
        assertEquals(1, first.path("input").path("leverage").decimalValue().intValue());
        assertEquals("none", first.path("input").path("liquidityPolicy").asText());
        assertEquals(0, first.path("input").path("maxVolumeParticipationRate").decimalValue().intValue());
        assertEquals(1, first.path("input").path("fundingEvents").size());
        assertTrue(first.path("input").path("fundingEvents").get(0).path("datetime").asText().endsWith("+00:00"));

        JsonNode replay = service.submit(owner, submission("key-one", true));
        assertEquals(firstId, replay.path("jobId").asText());
        verify(trading, times(1)).prepareResearchBacktest(any());
        verify(market, times(1)).fundingHistory(anyString(), anyLong(), anyLong());

        assertTrue(service.processNext());
        JsonNode completed = service.detail(owner, firstId);
        assertEquals("SUCCEEDED", completed.path("status").asText());
        assertEquals(firstId, completed.path("result").path("jobId").asText());
        assertEquals(first.path("inputDigest").asText(), completed.path("result").path("inputDigest").asText());
        assertEquals(1, completed.path("result").path("trades").size());
        assertEquals(5, completed.path("result").path("statistics").path("tradeNetPnl").decimalValue().intValue());
        assertEquals("research", completed.path("result").path("executionMode").asText());
        assertFalse(completed.path("result").path("executionValidation").path("capitalConstrained").asBoolean());
        assertFalse(completed.path("result").path("executionValidation").path("liquidityConstrained").asBoolean());
        assertTrue(completed.path("result").path("executionValidation").path("idealizedMatching").asBoolean());
        assertTrue(completed.path("result").path("executionValidation").path("limitations").get(0).asText()
                .contains("资金可行性"));

        QuantResearchJobService reopened = new QuantResearchJobService(
                repository, properties, trading, market, mapper,
                Clock.fixed(Instant.parse("2026-12-18T00:01:00Z"), ZoneOffset.UTC));
        assertEquals(completed.path("inputDigest").asText(),
                reopened.detail(owner, firstId).path("result").path("inputDigest").asText());
        assertEquals("completed", reopened.detail(owner, firstId).path("events").get(2).path("type").asText());

        JsonNode second = service.submit(owner, submission("key-two", true));
        assertTrue(service.processNext());
        JsonNode rerun = service.detail(owner, second.path("jobId").asText());
        assertEquals(completed.path("inputDigest").asText(), rerun.path("inputDigest").asText());
        assertEquals(completed.path("result").path("trades"),
                rerun.path("result").path("trades"));
        assertEquals(completed.path("result").path("statistics"),
                rerun.path("result").path("statistics"));
        assertEquals(completed.path("result").path("executionValidation"),
                rerun.path("result").path("executionValidation"));
    }

    @Test
    void sameIdempotencyKeyWithChangedInputIsRejectedAndOwnershipIsEnforced() throws Exception {
        JsonNode created = service.submit(owner, submission("same-key", false));
        ObjectNode changed = submission("same-key", false);
        changed.with("input").put("capital", 201);
        ResponseStatusException conflict = assertThrows(ResponseStatusException.class,
                () -> service.submit(owner, changed));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());

        ObjectNode changedMode = submission("same-key", false);
        changedMode.with("input").put("executionMode", "executable");
        ResponseStatusException modeConflict = assertThrows(ResponseStatusException.class,
                () -> service.submit(owner, changedMode));
        assertEquals(HttpStatus.CONFLICT, modeConflict.getStatusCode());

        ObjectNode constrained = executableSubmission("constraint-key", 4, 0.02);
        assertNotNull(service.submit(owner, constrained));
        ObjectNode changedConstraint = executableSubmission("constraint-key", 5, 0.02);
        ResponseStatusException constraintConflict = assertThrows(ResponseStatusException.class,
                () -> service.submit(owner, changedConstraint));
        assertEquals(HttpStatus.CONFLICT, constraintConflict.getStatusCode());

        AuthPrincipal other = new AuthPrincipal("other", "account-other");
        ResponseStatusException hidden = assertThrows(ResponseStatusException.class,
                () -> service.detail(other, created.path("jobId").asText()));
        assertEquals(HttpStatus.NOT_FOUND, hidden.getStatusCode());
    }

    @Test
    void taskTypeCanBeDisabledIndependentlyWithoutLosingQueuedJobs() throws Exception {
        JsonNode queued = service.submit(owner, submission("queued-key", false));
        service.setTypeEnabled(owner, "BACKTEST", false);
        ResponseStatusException disabled = assertThrows(ResponseStatusException.class,
                () -> service.submit(owner, submission("blocked-key", false)));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, disabled.getStatusCode());
        assertFalse(service.processNext());
        assertEquals("QUEUED", service.detail(owner, queued.path("jobId").asText()).path("status").asText());
        assertFalse(service.types().path("types").get(0).path("effectiveEnabled").asBoolean());

        service.setTypeEnabled(owner, "BACKTEST", true);
        assertTrue(service.processNext());
        assertEquals("SUCCEEDED", service.detail(owner, queued.path("jobId").asText()).path("status").asText());
    }

    @Test
    void failureStaysPersistedAfterReopenAndDoesNotLookSuccessful() throws Exception {
        doThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "上游回测失败：测试原因"))
                .when(trading).executeFrozenBacktest(any());
        JsonNode submitted = service.submit(owner, submission("failure-key", false));
        assertTrue(service.processNext());
        QuantResearchJobService reopened = new QuantResearchJobService(
                repository, properties, trading, market, mapper, Clock.systemUTC());
        JsonNode detail = reopened.detail(owner, submitted.path("jobId").asText());
        assertEquals("FAILED", detail.path("status").asText());
        assertTrue(detail.path("error").asText().contains("上游回测失败"));
        assertTrue(detail.path("result").isMissingNode() || detail.path("result").isNull());
        assertEquals("failed", detail.path("events").get(detail.path("events").size() - 1).path("type").asText());
    }

    @Test
    void tamperedResultDigestOrLedgerIsRejectedAndPersistedAsFailure() throws Exception {
        JsonNode submitted = service.submit(owner, submission("tampered-key", false));
        doAnswer(invocation -> {
            ObjectNode tampered = result(invocation.getArgument(0));
            tampered.put("inputDigest", "0".repeat(64));
            return tampered;
        }).when(trading).executeFrozenBacktest(any());
        assertTrue(service.processNext());
        JsonNode digestFailure = service.detail(owner, submitted.path("jobId").asText());
        assertEquals("FAILED", digestFailure.path("status").asText());
        assertTrue(digestFailure.path("error").asText().contains("摘要"));
        assertTrue(digestFailure.path("result").isMissingNode() || digestFailure.path("result").isNull());

        JsonNode ledgerJob = service.submit(owner, submission("ledger-key", false));
        doAnswer(invocation -> {
            ObjectNode tampered = result(invocation.getArgument(0));
            tampered.withObject("equityReconciliation").put("endingEquity", 211).put("balanced", true);
            var equity = tampered.putArray("equity");
            equity.addObject().put("openingBalance", 200).put("balance", 211);
            return tampered;
        }).when(trading).executeFrozenBacktest(any());
        assertTrue(service.processNext());
        JsonNode ledgerFailure = service.detail(owner, ledgerJob.path("jobId").asText());
        assertEquals("FAILED", ledgerFailure.path("status").asText());
        assertTrue(ledgerFailure.path("error").asText().contains("对账"));
    }

    @Test
    void exportContainsTradesMetricsAndUnfilledReasons() throws Exception {
        JsonNode submitted = service.submit(owner, submission("export-key", false));
        assertTrue(service.processNext());
        QuantResearchJobService.ExportFile csv = service.export(owner, submitted.path("jobId").asText(), "csv");
        String text = new String(csv.content(), StandardCharsets.UTF_8);
        assertTrue(text.contains("job.jobId"));
        assertTrue(text.contains("trade.netPnl"));
        assertTrue(text.contains("unfilled.reason"));
        assertTrue(text.contains("reconciliation.endingEquity"));
        QuantResearchJobService.ExportFile json = service.export(owner, submitted.path("jobId").asText(), "json");
        assertEquals(submitted.path("jobId").asText(), mapper.readTree(json.content()).path("jobId").asText());
    }

    @Test
    void fundingEventsDeduplicateSameRateAndRejectConflictFractionalAndLateTimes() throws Exception {
        long at = START.toEpochMilli() + 100 * BAR_MS;
        ArrayNode duplicates = mapper.createArrayNode();
        duplicates.addObject().put("time", at).put("rate", 0.0001);
        duplicates.addObject().put("time", at).put("rate", 0.0001);
        doAnswer(invocation -> duplicates).when(market).fundingHistory(anyString(), anyLong(), anyLong());
        JsonNode created = service.submit(owner, submission("dedup-key", true));
        assertEquals(1, created.path("input").path("fundingEvents").size());

        ArrayNode conflicting = mapper.createArrayNode();
        conflicting.addObject().put("time", at).put("rate", 0.0001);
        conflicting.addObject().put("time", at).put("rate", 0.0002);
        doAnswer(invocation -> conflicting).when(market).fundingHistory(anyString(), anyLong(), anyLong());
        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.submit(owner, submission("conflict-key", true)));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, error.getStatusCode());

        ArrayNode fractional = mapper.createArrayNode();
        fractional.addObject().put("time", BigDecimal.valueOf(at).add(new BigDecimal("0.9")))
                .put("rate", 0.0001);
        doAnswer(invocation -> fractional).when(market).fundingHistory(anyString(), anyLong(), anyLong());
        ResponseStatusException fractionalError = assertThrows(ResponseStatusException.class,
                () -> service.submit(owner, submission("fractional-key", true)));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, fractionalError.getStatusCode());
        assertTrue(fractionalError.getReason().contains("整数毫秒"));

        ArrayNode late = mapper.createArrayNode();
        late.addObject().put("time", START.toEpochMilli() + 99 * BAR_MS).put("rate", 0.0001);
        doAnswer(invocation -> late).when(market).fundingHistory(anyString(), anyLong(), anyLong());
        ResponseStatusException lateError = assertThrows(ResponseStatusException.class,
                () -> service.submit(owner, submission("late-key", true)));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, lateError.getStatusCode());
        assertTrue(lateError.getReason().contains("对齐"));
        assertEquals(1, repository.list(owner.accountId(), "BACKTEST", null, 10).size());
    }

    @Test
    void executableValidationFreezesConstraintsAndReplaysDeterministically() throws Exception {
        JsonNode first = service.submit(owner, executableSubmission("exec-key-one", 4, 0.02));
        String firstId = first.path("jobId").asText();
        assertEquals("executable", first.path("executionMode").asText());
        assertEquals("executable", first.path("input").path("executionMode").asText());
        assertEquals(4, first.path("input").path("leverage").decimalValue().intValue());
        assertEquals("bar_volume_participation", first.path("input").path("liquidityPolicy").asText());
        assertEquals(0, first.path("input").path("maxVolumeParticipationRate").decimalValue()
                .compareTo(new BigDecimal("0.02")));
        assertEquals(20, first.path("input").path("maxLeverage").decimalValue().intValue());

        assertTrue(service.processNext());
        JsonNode completed = service.detail(owner, firstId);
        assertEquals("SUCCEEDED", completed.path("status").asText());
        JsonNode validation = completed.path("result").path("executionValidation");
        assertEquals("executable", validation.path("mode").asText());
        assertTrue(validation.path("capitalConstrained").asBoolean());
        assertTrue(validation.path("liquidityConstrained").asBoolean());
        assertEquals("isolated_margin", validation.path("fundsModel").asText());
        assertEquals(4, validation.path("constraints").path("leverage").decimalValue().intValue());
        assertEquals(20, validation.path("constraints").path("maxLeverage").decimalValue().intValue());
        assertEquals(0, validation.path("constraints").path("maxVolumeParticipationRate").decimalValue()
                .compareTo(new BigDecimal("0.02")));
        assertTrue(validation.path("constraints").path("spotBuyingPower").isNull());
        assertEquals("next-bar-open-ohlc-all-or-none", validation.path("matchingModel").asText());
        assertTrue(validation.path("idealizedMatching").asBoolean());
        assertTrue(validation.path("limitations").get(0).asText().contains("盘口深度"));

        JsonNode second = service.submit(owner, executableSubmission("exec-key-two", 4, 0.02));
        assertTrue(service.processNext());
        JsonNode rerun = service.detail(owner, second.path("jobId").asText());
        assertEquals(completed.path("result").path("executionValidation"),
                rerun.path("result").path("executionValidation"));
        assertEquals(completed.path("result").path("trades"), rerun.path("result").path("trades"));
        assertEquals(completed.path("result").path("unfilledOrders"),
                rerun.path("result").path("unfilledOrders"));
        assertEquals(completed.path("result").path("funding"), rerun.path("result").path("funding"));
    }

    @Test
    void executableSpotValidationFreezesBuyingPowerAndBaseVolume() throws Exception {
        when(market.spotInstrument("BTC-USDT")).thenReturn(mapper.readTree("""
                {"instId":"BTC-USDT","instType":"SPOT","tickSz":"0.1","lotSz":"0.000001",
                 "minSz":"0.00001","baseCcy":"BTC","quoteCcy":"USDT","state":"live"}
                """));
        JsonNode created = service.submit(owner,
                executableSubmission("spot-exec-key", 1, 0.05, "BTC-USDT"));
        assertEquals("executable", created.path("input").path("executionMode").asText());
        assertEquals(1, created.path("input").path("maxLeverage").decimalValue().intValue());
        assertEquals(0, created.path("input").path("ctMult").decimalValue()
                .compareTo(BigDecimal.ONE));

        assertTrue(service.processNext());
        JsonNode validation = service.detail(owner, created.path("jobId").asText())
                .path("result").path("executionValidation");
        assertEquals("spot_cash", validation.path("fundsModel").asText());
        assertEquals(0, validation.path("constraints").path("spotBuyingPower").decimalValue()
                .compareTo(new BigDecimal("200")));
        assertEquals("base", validation.path("constraints").path("volumeUnit").asText());
        assertEquals(1, validation.path("constraints").path("maxLeverage").decimalValue().intValue());
    }

    @Test
    void executableLeverageContractMultiplierAndQuantityRulesAreEnforced() throws Exception {
        ResponseStatusException tooLeveraged = assertThrows(ResponseStatusException.class,
                () -> service.submit(owner, executableSubmission("too-high-leverage", 21, 0.01)));
        assertEquals(HttpStatus.BAD_REQUEST, tooLeveraged.getStatusCode());
        assertTrue(tooLeveraged.getReason().contains("maxLeverage"));

        when(market.spotInstrument("BTC-USDT")).thenReturn(mapper.readTree("""
                {"instId":"BTC-USDT","instType":"SPOT","tickSz":"0.1","lotSz":"0.000001",
                 "minSz":"0.00001","baseCcy":"BTC","quoteCcy":"USDT","state":"live"}
                """));
        ResponseStatusException spotLeveraged = assertThrows(ResponseStatusException.class,
                () -> service.submit(owner, executableSubmission("spot-leverage", 2, 0.01, "BTC-USDT")));
        assertEquals(HttpStatus.BAD_REQUEST, spotLeveraged.getStatusCode());
        assertTrue(spotLeveraged.getReason().contains("现货"));

        ObjectNode invalidStep = submission("invalid-steps", false);
        invalidStep.with("input").put("minSize", 0.015).put("lotSize", 0.01);
        ResponseStatusException stepError = assertThrows(ResponseStatusException.class,
                () -> service.submit(owner, invalidStep));
        assertEquals(HttpStatus.BAD_REQUEST, stepError.getStatusCode());
        assertTrue(stepError.getReason().contains("整数倍"));

        when(market.instrument("BTC-USDT-SWAP")).thenReturn(mapper.readTree("""
                {"instId":"BTC-USDT-SWAP","instType":"SWAP","tickSz":"0.1","lotSz":"0.01",
                 "minSz":"0.01","ctVal":"0.01","ctMult":"2","ctType":"linear","settleCcy":"USDT",
                 "ctValCcy":"BTC","state":"live","maxLeverage":"20"}
                """));
        JsonNode multiplied = service.submit(owner, submission("ct-mult-key", false));
        assertEquals(0, multiplied.path("input").path("size").decimalValue()
                .compareTo(new BigDecimal("0.02")));
        assertEquals(0, multiplied.path("input").path("ctMult").decimalValue()
                .compareTo(new BigDecimal("2")));

        when(market.instrument("BTC-USDT-SWAP")).thenReturn(mapper.readTree("""
                {"instId":"BTC-USDT-SWAP","instType":"SWAP","tickSz":"0.1","lotSz":"0.01",
                 "minSz":"0.01","ctVal":"0.01","ctMult":"0","ctType":"linear","settleCcy":"USDT",
                 "ctValCcy":"BTC","state":"live","maxLeverage":"20"}
                """));
        ResponseStatusException multiplierError = assertThrows(ResponseStatusException.class,
                () -> service.submit(owner, submission("bad-mult-key", false)));
        assertEquals(HttpStatus.BAD_GATEWAY, multiplierError.getStatusCode());
    }

    @Test
    void tamperedFundingSettlementTimeRateOrCountsAreRejected() throws Exception {
        JsonNode wrongTimeJob = service.submit(owner, submission("funding-time-key", true));
        doAnswer(invocation -> {
            ObjectNode tampered = result(invocation.getArgument(0));
            ((ObjectNode) tampered.withObject("funding").withArray("events").get(0))
                    .put("datetime", START.plusMillis(99 * BAR_MS).toString());
            return tampered;
        }).when(trading).executeFrozenBacktest(any());
        assertTrue(service.processNext());
        JsonNode wrongTime = service.detail(owner, wrongTimeJob.path("jobId").asText());
        assertEquals("FAILED", wrongTime.path("status").asText());
        assertTrue(wrongTime.path("error").asText().contains("时点"));

        JsonNode wrongRateJob = service.submit(owner, submission("funding-rate-key", true));
        doAnswer(invocation -> {
            ObjectNode tampered = result(invocation.getArgument(0));
            ((ObjectNode) tampered.withObject("funding").withArray("events").get(0))
                    .put("rate", 0.0002);
            return tampered;
        }).when(trading).executeFrozenBacktest(any());
        assertTrue(service.processNext());
        JsonNode wrongRate = service.detail(owner, wrongRateJob.path("jobId").asText());
        assertEquals("FAILED", wrongRate.path("status").asText());
        assertTrue(wrongRate.path("error").asText().contains("费率"));

        JsonNode wrongCountJob = service.submit(owner, submission("funding-count-key", true));
        doAnswer(invocation -> {
            ObjectNode tampered = result(invocation.getArgument(0));
            tampered.withObject("funding").put("chargedCount", 2);
            return tampered;
        }).when(trading).executeFrozenBacktest(any());
        assertTrue(service.processNext());
        JsonNode wrongCount = service.detail(owner, wrongCountJob.path("jobId").asText());
        assertEquals("FAILED", wrongCount.path("status").asText());
        assertTrue(wrongCount.path("error").asText().contains("计数"));
    }

    @Test
    void tamperedExecutionModeConstraintOrIdealizedBoundaryIsRejected() throws Exception {
        JsonNode modeJob = service.submit(owner, submission("mode-tamper-key", false));
        doAnswer(invocation -> {
            ObjectNode tampered = result(invocation.getArgument(0));
            tampered.put("executionMode", "executable");
            return tampered;
        }).when(trading).executeFrozenBacktest(any());
        assertTrue(service.processNext());
        JsonNode modeFailure = service.detail(owner, modeJob.path("jobId").asText());
        assertEquals("FAILED", modeFailure.path("status").asText());
        assertTrue(modeFailure.path("error").asText().contains("执行模式"));

        JsonNode constraintJob = service.submit(owner, submission("constraint-tamper-key", false));
        doAnswer(invocation -> {
            ObjectNode tampered = result(invocation.getArgument(0));
            tampered.with("executionValidation").with("constraints").put("leverage", 2);
            return tampered;
        }).when(trading).executeFrozenBacktest(any());
        assertTrue(service.processNext());
        JsonNode constraintFailure = service.detail(owner, constraintJob.path("jobId").asText());
        assertEquals("FAILED", constraintFailure.path("status").asText());
        assertTrue(constraintFailure.path("error").asText().contains("杠杆"));

        JsonNode boundaryJob = service.submit(owner, submission("boundary-tamper-key", false));
        doAnswer(invocation -> {
            ObjectNode tampered = result(invocation.getArgument(0));
            tampered.with("executionValidation").put("idealizedMatching", false);
            return tampered;
        }).when(trading).executeFrozenBacktest(any());
        assertTrue(service.processNext());
        JsonNode boundaryFailure = service.detail(owner, boundaryJob.path("jobId").asText());
        assertEquals("FAILED", boundaryFailure.path("status").asText());
        assertTrue(boundaryFailure.path("error").asText().contains("理想撮合"));
    }

    @Test
    void publicInstrumentLookupReturnsTheSameConstraintsForSpotAndSwap() throws Exception {
        when(market.spotInstrument("BTC-USDT")).thenReturn(mapper.readTree("""
                {"instId":"BTC-USDT","instType":"SPOT","tickSz":"0.1","lotSz":"0.000001",
                 "minSz":"0.00001","baseCcy":"BTC","quoteCcy":"USDT","state":"live"}
                """));
        JsonNode spot = service.instrument("BTC-USDT");
        assertEquals("SPOT", spot.path("marketType").asText());
        assertEquals("0.1", spot.path("tickSz").asText());
        assertEquals("0.000001", spot.path("lotSz").asText());
        assertEquals(1, spot.path("ctVal").asInt());
        assertEquals(1, spot.path("ctMult").decimalValue().intValue());
        assertEquals(1, spot.path("maxLeverage").decimalValue().intValue());

        JsonNode swap = service.instrument("BTC-USDT-SWAP");
        assertEquals("SWAP", swap.path("marketType").asText());
        assertEquals("0.01", swap.path("ctVal").asText());
        assertEquals(1, swap.path("ctMult").decimalValue().intValue());
        assertEquals(20, swap.path("maxLeverage").decimalValue().intValue());
        assertEquals("0.01", swap.path("minSz").asText());
    }

    private ObjectNode submission(String key, boolean includeFunding) {
        ObjectNode input = mapper.createObjectNode()
                .put("templateId", "double-ma").put("instId", "BTC-USDT-SWAP").put("bar", "4H")
                .put("bars", 300).put("capital", 200).put("rate", 0.001).put("slippage", 0)
                .put("priceTick", 0.1).put("minSize", 0.01).put("lotSize", 0.01)
                .put("seed", 7).put("strategyVersion", "1.0.0")
                .put("includeFunding", includeFunding)
                .put("matchingRule", QuantResearchBacktestRequest.MATCHING_RULE);
        input.putObject("parameters").put("fast_window", 10).put("slow_window", 20);
        return mapper.createObjectNode().put("taskType", "BACKTEST").put("idempotencyKey", key)
                .set("input", input);
    }

    private ObjectNode executableSubmission(String key, double leverage, double participationRate) {
        return executableSubmission(key, leverage, participationRate, "BTC-USDT-SWAP");
    }

    private ObjectNode executableSubmission(String key, double leverage, double participationRate, String instId) {
        ObjectNode submission = submission(key, false);
        submission.with("input").put("instId", instId).put("executionMode", "executable")
                .put("leverage", leverage).put("maxVolumeParticipationRate", participationRate);
        return submission;
    }

    private JsonNode catalog() throws Exception {
        return mapper.readTree("""
                {
                  "engine":{"name":"vn.py CTA","ctaCommit":"commit-fixture"},
                  "templates":[{
                    "id":"double-ma","version":"1.0.0","versions":["1.0.0"],
                    "codeDigest":"%s",
                    "parameters":[
                      {"key":"fast_window","type":"integer"},
                      {"key":"slow_window","type":"integer"}
                    ]
                  }]
                }
                """.formatted(CODE_DIGEST));
    }

    private JsonNode swapSpec() throws Exception {
        return mapper.readTree("""
                {
                  "instId":"BTC-USDT-SWAP","instType":"SWAP","tickSz":"0.1","lotSz":"0.01",
                  "minSz":"0.01","ctVal":"0.01","ctType":"linear","settleCcy":"USDT",
                  "ctValCcy":"BTC","state":"live","maxLeverage":"20"
                }
                """);
    }

    private ObjectNode frozenPayload(QuantResearchBacktestRequest request) {
        ObjectNode payload = request.payload().deepCopy();
        payload.put("dataSource", "database").put("actualBars", 300);
        ArrayNode candles = payload.putArray("candles");
        for (int index = 0; index < 300; index++) {
            Instant time = START.plusMillis(index * BAR_MS);
            candles.addObject().put("datetime", time.toString())
                    .put("open", 100 + index * 0.01).put("high", 101 + index * 0.01)
                    .put("low", 99 + index * 0.01).put("close", 100.5 + index * 0.01)
                    .put("volume", index == 250 ? 0 : 1.25).put("confirmed", true);
        }
        return payload;
    }

    private ObjectNode result(ObjectNode frozen) {
        boolean includeFunding = frozen.path("includeFunding").asBoolean();
        BigDecimal fundingFee = includeFunding ? BigDecimal.ONE : BigDecimal.ZERO;
        BigDecimal endingEquity = new BigDecimal("209").add(fundingFee);
        ObjectNode result = mapper.createObjectNode();
        result.put("runId", UUID.randomUUID().toString())
                .put("templateId", frozen.path("templateId").asText())
                .put("instId", frozen.path("instId").asText())
                .put("bar", frozen.path("bar").asText())
                .put("strategyVersion", frozen.path("strategyVersion").asText())
                .put("strategyCodeDigest", frozen.path("strategyCodeDigest").asText())
                .put("startingBudget", frozen.path("capital").decimalValue())
                .put("budgetReferenceUsdt", 200)
                .put("seed", frozen.path("seed").asLong())
                .put("matchingRule", frozen.path("matchingRule").asText())
                .put("executionMode", frozen.path("executionMode").asText("research"));
        var types = new java.util.LinkedHashMap<String, String>();
        frozen.path("parameterTypes").fields().forEachRemaining(entry -> types.put(entry.getKey(), entry.getValue().asText()));
        result.put("inputDigest", QuantResearchDigest.inputDigest(
                frozen, frozen.path("strategyCodeDigest").asText(), types));
        result.put("requestDigest", QuantResearchDigest.requestDigest(
                frozen, frozen.path("strategyCodeDigest").asText(), types));
        ObjectNode contract = result.putObject("contract");
        for (String field : new String[]{"instId", "marketType", "size", "priceTick", "minSize", "lotSize"}) {
            contract.set(field, frozen.path(field).deepCopy());
        }
        result.set("executionValidation", executionValidation(frozen));
        result.putArray("trades").addObject()
                .put("tradeId", "t-1").put("datetime", "2025-01-10T00:00:00+00:00")
                .put("direction", "LONG").put("offset", "OPEN").put("price", 100.5)
                .put("volume", 0.01).put("fee", 0.2).put("fundingFee", 0).put("netPnl", 5)
                .put("cashFlow", 5);
        result.putArray("unfilledOrders").addObject()
                .put("orderId", "o-1").put("reasonCode", "ZERO_VOLUME").put("reason", "下一根K线零成交量");
        result.putArray("equity").addObject()
                .put("date", "2025-01-10").put("openingBalance", 200)
                .put("balance", endingEquity).put("netPnl", new BigDecimal("9").add(fundingFee))
                .put("funding", fundingFee);
        result.putObject("statistics").put("tradeNetPnl", 5)
                .put("totalNetPnl", new BigDecimal("9").add(fundingFee))
                .put("endBalance", endingEquity).put("totalTradeCount", 1);
        ObjectNode funding = result.putObject("funding");
        funding.put("enabled", includeFunding).put("totalFee", fundingFee)
                .put("eventCount", frozen.path("fundingEvents").size())
                .put("chargedCount", includeFunding ? 1 : 0);
        ArrayNode fundingEvents = funding.putArray("events");
        if (includeFunding) {
            JsonNode configured = frozen.path("fundingEvents").get(0);
            ObjectNode event = fundingEvents.addObject();
            event.set("datetime", configured.path("datetime").deepCopy());
            event.set("rate", configured.path("rate").deepCopy());
            event
                    .put("fee", 1).put("notional", 10000).put("positionBefore", 0.01)
                    .put("markPrice", 10000);
        }
        result.putObject("equityReconciliation")
                .put("startingEquity", 200).put("endingEquity", endingEquity)
                .put("endingUnrealizedPnl", 4).put("tradeNetPnl", 5)
                .put("balanced", true);
        result.put("dataSource", frozen.path("dataSource").asText())
                .put("actualBars", 300);
        result.set("dataRange", frozen.path("dataRange").deepCopy());
        return result;
    }

    private ObjectNode executionValidation(ObjectNode frozen) {
        boolean executable = "executable".equals(frozen.path("executionMode").asText("research"));
        boolean spot = "SPOT".equals(frozen.path("marketType").asText());
        BigDecimal capital = frozen.path("capital").decimalValue();
        ObjectNode validation = mapper.createObjectNode();
        validation.put("mode", frozen.path("executionMode").asText("research"))
                .put("capitalConstrained", executable)
                .put("liquidityConstrained", executable)
                .put("fundsModel", !executable ? "none"
                        : spot ? "spot_cash" : "isolated_margin");
        ObjectNode constraints = validation.putObject("constraints");
        constraints.put("startingCapital", capital)
                .put("leverage", frozen.path("leverage").decimalValue())
                .put("maxLeverage", frozen.path("maxLeverage").decimalValue())
                .put("liquidityPolicy", frozen.path("liquidityPolicy").asText())
                .put("maxVolumeParticipationRate", frozen.path("maxVolumeParticipationRate").decimalValue())
                .put("volumeUnit", spot ? "base" : "contract")
                .put("quantityRule", "min_size_and_lot_step");
        if (spot && executable) constraints.put("spotBuyingPower", capital);
        else constraints.putNull("spotBuyingPower");
        ObjectNode usage = validation.putObject("capitalUsage");
        usage.put("initialCapital", capital)
                .put("endingOccupiedCapital", 0).put("endingReservedCapital", 0)
                .put("endingAvailableCapital", capital).put("peakOrderNotional", 0);
        validation.putObject("counts").put("rejectedOrders", 0)
                .put("liquidityDeferredOrders", 0).put("unfilledAtEnd", 1);
        validation.put("matchingModel", "next-bar-open-ohlc-all-or-none")
                .put("idealizedMatching", true);
        validation.putArray("limitations").add(executable
                ? "仍采用下一根K线OHLC全成或全不成，未模拟盘口深度、排队和盘中路径。"
                : "研究回放未约束资金和流动性，不得用于资金可行性判断。");
        return validation;
    }
}
