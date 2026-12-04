package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static com.stockvision.quant.QuantLiveModels.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class QuantLiveServiceTest {
    private static final Instant NOW = Instant.parse("2026-10-10T07:00:20Z");
    private static final Instant LAST = Instant.parse("2026-10-10T06:45:00Z");
    private static final String OWNER = "1a027754-7359-4d35-8dd4-c33579c6e501";
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, Session> stored = new LinkedHashMap<>();
    private final Map<String, Map<String, JsonNode>> own = new LinkedHashMap<>();
    private final Map<String, Instant> attemptedAt = new LinkedHashMap<>();
    private final Map<String, JsonNode> savedIntents = new LinkedHashMap<>();
    private Instant clockTime;
    private QuantLiveRepository repository;
    private QuantTradingService history;
    private QuantServiceClient runtime;
    private OKXDemoGateway gateway;
    private QuantLiveService service;
    private ObjectNode snapshot;
    private ObjectNode startResponse;
    private ObjectNode stepResponse;

    @BeforeEach void setUp() {
        repository = mock(QuantLiveRepository.class); history = mock(QuantTradingService.class);
        runtime = mock(QuantServiceClient.class); gateway = mock(OKXDemoGateway.class);
        clockTime = NOW;
        Clock liveClock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return clockTime; }
        };
        service = new QuantLiveService(repository, history, runtime, gateway, mapper, liveClock);
        snapshot = mapper.createObjectNode();
        snapshot.putObject("connection").put("configured", true).put("connected", true).put("posMode", "net_mode").put("acctLv", "2");
        snapshot.putObject("account").put("equity", 50000);
        snapshot.putArray("positions"); snapshot.putArray("orders"); snapshot.putArray("trades");
        startResponse = response(); stepResponse = response();
        when(gateway.configured()).thenReturn(true);
        when(gateway.connection()).thenAnswer(call -> snapshot.path("connection").deepCopy());
        when(gateway.state()).thenAnswer(call -> snapshot.deepCopy());
        when(gateway.isolatedLeverage(anyString())).thenReturn(BigDecimal.valueOf(3));
        when(gateway.pendingOrders(anyString())).thenReturn(mapper.createArrayNode());
        when(gateway.instrument(anyString())).thenAnswer(call -> mapper.createObjectNode().put("instId", call.getArgument(0, String.class))
                .put("state", "live").put("settleCcy", "USDT").put("ctType", "linear")
                .put("lotSz", new BigDecimal("0.01")).put("minSz", new BigDecimal("0.01")).put("tickSz", new BigDecimal("0.1")));
        when(gateway.ticker(anyString())).thenReturn(mapper.createObjectNode().put("datetime", NOW.toString()).put("last", 60000).put("bidPrice", 59999).put("askPrice", 60001));
        when(history.prepareLiveHistory(any())).thenAnswer(call -> {
            QuantBacktestRequest request = call.getArgument(0);
            ObjectNode payload = request.payload().deepCopy(); payload.putArray("candles").addObject().put("datetime", LAST.toString()); return payload;
        });
        when(history.liveCandles(anyString(), anyString(), any())).thenReturn(mapper.createArrayNode());
        when(runtime.live(anyString(), any())).thenAnswer(call -> switch (call.getArgument(0, String.class)) {
            case "start" -> startResponse.deepCopy(); case "step" -> stepResponse.deepCopy(); default -> response();
        });
        doAnswer(call -> { Session session = call.getArgument(0); stored.put(session.sessionId(), session); own.put(session.sessionId(), new LinkedHashMap<>()); return null; }).when(repository).insert(any());
        doAnswer(call -> {
            for (String id : call.<List<String>>getArgument(2)) {
                Session old = stored.get(id);
                stored.put(id, new Session(id, old.accountId(), old.templateId(), old.strategyName(), old.instId(), old.bar(),
                        old.parameters(), old.unitVolume(), old.priceTick(), old.status(), old.terminalStatus(), old.createdAt(),
                        old.updatedAt(), old.lastBarTime(), old.lastTickTime(), old.message(), old.runtime(), call.getArgument(3)));
            }
            return null;
        }).when(repository).confirmFlat(anyString(), anyString(), anyList(), any());
        when(repository.active()).thenAnswer(call -> stored.values().stream().filter(session -> Set.of("STARTING", "RUNNING", "RECOVERING", "STOPPING", "FLATTENING").contains(session.status())).toList());
        when(repository.sessions(anyString())).thenAnswer(call -> stored.values().stream().filter(session -> session.accountId().equals(call.getArgument(0))).toList());
        when(repository.instrumentSessions(anyString())).thenAnswer(call -> stored.values().stream().filter(session -> session.instId().equals(call.getArgument(0))).toList());
        when(repository.find(anyString(), anyString())).thenAnswer(call -> Optional.ofNullable(stored.get(call.getArgument(1))).filter(session -> session.accountId().equals(call.getArgument(0))));
        doAnswer(call -> {
            String id = call.getArgument(0); Session old = stored.get(id);
            stored.put(id, new Session(id, old.accountId(), old.templateId(), old.strategyName(), old.instId(), old.bar(), old.parameters(), old.unitVolume(), old.priceTick(),
                    call.getArgument(1), call.getArgument(2), old.createdAt(), call.getArgument(3), call.getArgument(6), call.getArgument(7), call.getArgument(4), call.getArgument(5)));
            return null;
        }).when(repository).update(anyString(), anyString(), anyString(), any(), anyString(), any(), any(), any());
        doAnswer(call -> { Session session = call.getArgument(0); own.get(session.sessionId()).putIfAbsent(call.getArgument(1), null); attemptedAt.put(call.getArgument(1), call.getArgument(2)); return null; }).when(repository).own(any(), anyString(), any());
        doAnswer(call -> { attemptedAt.put(call.getArgument(1), call.getArgument(2)); return null; }).when(repository).uncertainAttempt(any(), anyString(), any());
        when(repository.owns(any(), anyString())).thenAnswer(call -> { Session session = call.getArgument(0); return own.getOrDefault(session.sessionId(), Map.of()).containsKey(call.getArgument(1)); });
        doAnswer(call -> { Session session = call.getArgument(0); JsonNode order = call.getArgument(1); own.get(session.sessionId()).put(order.path("clientOrderId").asText(), order); return null; }).when(repository).saveOrder(any(), any());
        when(repository.links(any())).thenAnswer(call -> { Session session = call.getArgument(0); return own.getOrDefault(session.sessionId(), Map.of()).entrySet().stream().map(entry -> new QuantLiveRepository.Owned(entry.getKey(), entry.getValue(), attemptedAt.get(entry.getKey()), savedIntents.get(entry.getKey()))).toList(); });
        doAnswer(call -> { savedIntents.putIfAbsent(call.getArgument(1), call.getArgument(2)); return null; }).when(repository).saveIntent(any(), anyString(), any());
        when(repository.orders(any())).thenAnswer(call -> { Session session = call.getArgument(0); return own.getOrDefault(session.sessionId(), Map.of()).values().stream().filter(java.util.Objects::nonNull).toList(); });
        when(gateway.place(any())).thenAnswer(call -> {
            JsonNode intent = call.getArgument(0); ObjectNode order = intent.deepCopy();
            order.put("orderId", UUID.randomUUID().toString()).put("marginMode", "isolated").put("status", "NOTTRADED").put("traded", 0);
            snapshot.withArray("orders").add(order); return order;
        });
        when(gateway.order(anyString(), anyString())).thenAnswer(call -> {
            String client = call.getArgument(1);
            for (JsonNode order : snapshot.path("orders")) if (client.equals(order.path("clientOrderId").asText())) return order;
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到委托。");
        });
        when(gateway.cancel(anyString(), anyString())).thenAnswer(call -> {
            String client = call.getArgument(1);
            for (JsonNode order : snapshot.path("orders")) if (client.equals(order.path("clientOrderId").asText())) return ((ObjectNode) order).put("status", "CANCELLED");
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到委托。");
        });
    }

    @Test void missingCredentialsRejectsStartWithoutHistoryPersistenceOrOrders() {
        when(gateway.configured()).thenReturn(false);
        ResponseStatusException failure = assertThrows(ResponseStatusException.class, () -> service.start(OWNER, input()));
        assertEquals(503, failure.getStatusCode().value()); verifyNoInteractions(repository, history, runtime);
        verify(gateway, never()).place(any());
    }

    @Test void stopAndCloseCancelsExistingOrdersThenVerifiesBothPartialAndFinalFills() {
        SessionData session = service.start(OWNER, input());
        String symbol = session.instId();
        String opening = UUID.randomUUID().toString();
        ObjectNode original = mapper.createObjectNode().put("clientOrderId", opening).put("orderId", "open")
                .put("instId", symbol).put("direction", "LONG").put("marginMode", "isolated")
                .put("status", "PARTTRADED").put("volume", 3).put("traded", 2);
        own.get(session.sessionId()).put(opening, original);
        snapshot.withArray("orders").add(original);
        setPosition(symbol, 2);
        when(gateway.placeProtectiveClose(any())).thenAnswer(call -> {
            JsonNode intent = call.getArgument(0);
            assertEquals("CLOSE", intent.path("offset").asText());
            assertEquals("SHORT", intent.path("direction").asText());
            assertTrue(intent.path("exchangeReduceOnly").asBoolean());
            int volume = intent.path("volume").asInt();
            assertEquals(snapshot.path("positions").get(0).path("volume").asInt(), volume);
            setPosition(symbol, volume - 1);
            return ((ObjectNode) intent.deepCopy()).put("orderId", UUID.randomUUID().toString()).put("traded", 1)
                    .put("marginMode", "isolated").put("status", volume > 1 ? "CANCELLED" : "ALLTRADED");
        });

        assertEquals("STOPPING", service.stopAndClose(OWNER, session.sessionId()).status());
        service.poll();
        assertEquals("FLATTENING", stored.get(session.sessionId()).status());
        verify(gateway).cancel(symbol, opening);
        verify(gateway, never()).placeProtectiveClose(any());
        service.poll();
        assertEquals("FLATTENING", stored.get(session.sessionId()).status());
        service.stopAndClose(OWNER, session.sessionId());
        service.poll();
        verify(gateway).placeProtectiveClose(any());
        clockTime = NOW.plusSeconds(16);
        service.poll();
        assertEquals("FLATTENING", stored.get(session.sessionId()).status());
        service.poll();
        assertEquals("STOPPED", stored.get(session.sessionId()).status());
        verify(gateway, times(2)).placeProtectiveClose(any());
        verify(runtime, never()).live(eq("step"), any());
    }

    @Test void stopAndCloseLeavesAnUnattributedPositionUntouched() {
        SessionData session = service.start(OWNER, input());
        setPosition(session.instId(), 2);
        service.stopAndClose(OWNER, session.sessionId());
        service.poll();
        service.poll();
        assertEquals("FLATTENING", stored.get(session.sessionId()).status());
        verify(gateway, never()).placeProtectiveClose(any());
    }

    private void setPosition(String symbol, int contracts) {
        snapshot.withArray("positions").removeAll();
        if (contracts != 0) snapshot.withArray("positions").addObject().put("instId", symbol)
                .put("marginMode", "isolated").put("volume", contracts);
    }

    @ParameterizedTest
    @ValueSource(strings = {"double-ma", "ema-cross", "boll-channel", "atr-rsi", "dual-thrust", "turtle-signal",
            "adx-regime", "tsmom", "zscore-reversion", "supertrend", "squeeze"})
    void realStartWarmsUpWithExplicitNotionalAndLeverageWithoutPlacingAnOrder(String templateId) {
        ObjectNode request = realRequest().put("templateId", templateId);
        QuantLiveService real = new QuantLiveService(repository, history, runtime, gateway, mapper,
                Clock.fixed(NOW, ZoneOffset.UTC), OkxTradingEnvironment.REAL);
        var result = real.start(OWNER, request);
        assertEquals("RUNNING", result.status());
        assertEquals(templateId, result.templateId());
        assertEquals(0, new BigDecimal("0.16").compareTo(result.unitVolume()));
        verify(runtime).live(eq("start"), any());
        verify(gateway, never()).place(any());
        verify(gateway, never()).setIsolatedLeverage(anyString(), any());
    }

    @Test void realExecutionRejectsTheDemoOrderTestBeforeAccessingTheGateway() {
        ObjectNode request = realRequest().put("templateId", "test-strategy");
        QuantLiveService real = new QuantLiveService(repository, history, runtime, gateway, mapper,
                Clock.fixed(NOW, ZoneOffset.UTC), OkxTradingEnvironment.REAL);
        clearInvocations(gateway);
        var failure = assertThrows(ResponseStatusException.class, () -> real.start(OWNER, request));
        assertEquals(HttpStatus.BAD_REQUEST, failure.getStatusCode());
        assertEquals("委托测试策略仅支持模拟盘。", failure.getReason());
        verifyNoInteractions(gateway, history, runtime, repository);
    }

    @Test void trendPullbackCannotStartInRealTradingDuringValidation() {
        QuantLiveService real = new QuantLiveService(repository, history, runtime, gateway, mapper,
                Clock.fixed(NOW, ZoneOffset.UTC), OkxTradingEnvironment.REAL);
        var request = realRequest().put("templateId", "trend-pullback").put("bar", "4H");
        clearInvocations(gateway);
        var failure = assertThrows(ResponseStatusException.class, () -> real.start(OWNER, request));
        assertEquals(HttpStatus.BAD_REQUEST, failure.getStatusCode());
        assertEquals("趋势回踩策略处于模拟验证阶段。", failure.getReason());
        verifyNoInteractions(gateway, history, runtime, repository);
    }

    @ParameterizedTest
    @ValueSource(strings = {"turtle-signal", "adx-regime"})
    void realExecutionChecksTheMaximumPositionBeforeStarting(String templateId) {
        ObjectNode request = realRequest().put("templateId", templateId);
        if ("adx-regime".equals(templateId)) request.putObject("parameters").put("max_position", 4);
        snapshot.withObject("account").put("available", 100);
        QuantLiveService real = new QuantLiveService(repository, history, runtime, gateway, mapper,
                Clock.fixed(NOW, ZoneOffset.UTC), OkxTradingEnvironment.REAL);
        var failure = assertThrows(ResponseStatusException.class, () -> real.start(OWNER, request));
        assertEquals(HttpStatus.CONFLICT, failure.getStatusCode());
        assertTrue(failure.getReason().contains("策略最大仓位"));
        verifyNoInteractions(history, runtime, repository);
        verify(gateway, never()).place(any());
        verify(gateway, never()).setIsolatedLeverage(anyString(), any());
    }

    @Test void realWarmupCannotExecuteAnUnexpectedOrderOrAdjustLeverage() {
        ObjectNode request = realRequest().put("leverage", 2);
        startResponse.withArray("intents").add(placeIntent());
        QuantLiveService real = new QuantLiveService(repository, history, runtime, gateway, mapper,
                Clock.fixed(NOW, ZoneOffset.UTC), OkxTradingEnvironment.REAL);
        assertEquals(502, assertThrows(ResponseStatusException.class, () -> real.start(OWNER, request)).getStatusCode().value());
        verify(gateway, never()).place(any());
        verify(gateway, never()).setIsolatedLeverage(anyString(), any());
    }

    private ObjectNode realRequest() {
        snapshot.withObject("connection").put("environment", "REAL").put("tradePermission", true);
        snapshot.withObject("account").put("available", 300);
        ObjectNode instrument = ((ObjectNode) gateway.instrument("BTC-USDT-SWAP")).put("ctVal", "0.01").put("ctValCcy", "BTC");
        when(gateway.instrument("BTC-USDT-SWAP")).thenReturn(instrument);
        ((ObjectNode) gateway.ticker("BTC-USDT-SWAP")).put("instId", "BTC-USDT-SWAP");
        when(gateway.isolatedLeverage("BTC-USDT-SWAP")).thenReturn(BigDecimal.valueOf(3));
        ObjectNode request = input().put("unitNotionalUsdt", 100).put("leverage", 3);
        request.remove("unitVolume");
        return request;
    }
    @Test void anotherAccountCannotStopOwnedSessionOrReachAnyExchangeCleanup() {
        SessionData started = service.start(OWNER, input());
        clearInvocations(repository, runtime, history, gateway);
        String another = UUID.randomUUID().toString();
        var failure = assertThrows(ResponseStatusException.class, () -> service.stop(another, started.sessionId()));
        assertEquals(404, failure.getStatusCode().value());
        verify(repository).find(another, started.sessionId()); verifyNoMoreInteractions(repository);
        verifyNoInteractions(runtime, history, gateway);
        assertEquals("RUNNING", stored.get(started.sessionId()).status());
    }
    @Test void invalidParametersAreRejectedBeforeGatewayOrAccountReads() {
        ObjectNode input = input(); input.putObject("parameters").put("fast_window", 40).put("slow_window", 10);
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.start(OWNER, input)).getStatusCode().value());
        verifyNoInteractions(gateway, history, repository, runtime);
    }
    @Test void validatedSwapWarmupUsesRealExchangeUnitsAndNoIndependentCapital() {
        SessionData session = service.start(OWNER, input()); assertEquals("RUNNING", session.status());
        assertEquals(300, QuantLiveRequest.parse(input(), mapper).history().bars());
        ArgumentCaptor<JsonNode> payload = ArgumentCaptor.forClass(JsonNode.class); verify(runtime).live(eq("start"), payload.capture());
        assertEquals("BTC-USDT-SWAP", payload.getValue().path("instId").asText());
        assertEquals(0, new BigDecimal("1").compareTo(payload.getValue().path("unitVolume").decimalValue()));
        assertEquals(0, new BigDecimal("0.01").compareTo(payload.getValue().path("lotSize").decimalValue()));
        assertEquals(50000, payload.getValue().path("snapshot").path("account").path("equity").asInt());
        verify(gateway, never()).place(any());
    }

    @Test void additionalWatchlistSwapUsesItsExactMetadataAndIsIncludedInSessionState() {
        SessionData session = service.start(OWNER, input().put("instId", "QQQ-USDT-SWAP"));
        assertEquals("QQQ-USDT-SWAP", session.instId());
        when(gateway.cachedInstrument("QQQ-USDT-SWAP")).thenReturn(mapper.createObjectNode().put("instId", "QQQ-USDT-SWAP"));
        State state = service.state(OWNER);
        assertTrue(state.instruments().stream().anyMatch(value -> "QQQ-USDT-SWAP".equals(value.path("instId").asText())));
        verify(gateway, never()).place(any());
    }

    @Test void newSwapCannotStartWithAnotherProductInverseOrSuspendedMetadata() {
        for (ObjectNode metadata : List.of(
                mapper.createObjectNode().put("instId", "BTC-USDT-SWAP").put("settleCcy", "USDT").put("ctType", "linear").put("state", "live"),
                mapper.createObjectNode().put("instId", "QQQ-USDT-SWAP").put("settleCcy", "USD").put("ctType", "inverse").put("state", "live"),
                mapper.createObjectNode().put("instId", "QQQ-USDT-SWAP").put("settleCcy", "USDT").put("ctType", "linear").put("state", "suspend"))) {
            when(gateway.instrument("QQQ-USDT-SWAP")).thenReturn(metadata);
            assertThrows(ResponseStatusException.class, () -> service.start(OWNER, input().put("instId", "QQQ-USDT-SWAP")));
        }
        verifyNoInteractions(history, runtime); verify(repository, never()).insert(any()); verify(gateway, never()).place(any());
    }

    @Test void publicMetadataLookupDoesNotReadAccountOrRunStrategies() {
        assertEquals("XAU-USDT-SWAP", service.instrument("XAU-USDT-SWAP").path("instId").asText());
        verify(gateway, never()).state(); verify(gateway, never()).place(any()); verifyNoInteractions(repository, runtime, history);
    }

    @Test void accountStateDoesNotFetchUncachedPublicMetadata() {
        State result = service.state(OWNER);
        assertTrue(result.instruments().isEmpty());
        assertTrue(result.connection().path("connected").asBoolean());
        verify(gateway, never()).instrument(anyString());
        verify(gateway).cachedInstrument("BTC-USDT-SWAP");
        verify(gateway).cachedInstrument("ETH-USDT-SWAP");
        verify(gateway, never()).place(any());
    }

    @Test void accountFailureStillReturnsConnectionErrorWithoutFetchingPublicMetadata() {
        when(gateway.state()).thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "模拟盘连接暂不可用，请重试。"));
        State result = service.state(OWNER);
        assertFalse(result.connection().path("connected").asBoolean());
        assertTrue(result.connection().path("message").asText().contains("请重试"));
        assertTrue(result.instruments().isEmpty());
        verify(gateway, never()).instrument(anyString());
        verify(gateway, never()).place(any());
    }

    @Test void customFractionalPositionParametersReachRuntimeBeforeItsContractLotRounding() {
        ObjectNode input = input().put("templateId", "tsmom");
        input.putObject("parameters").put("fixed_size", 0.015).put("max_position", 0.015);
        SessionData session = service.start(OWNER, input);
        assertEquals("RUNNING", session.status()); assertEquals("时间序列动量", session.strategyName());
        ArgumentCaptor<JsonNode> payload = ArgumentCaptor.forClass(JsonNode.class);
        verify(runtime).live(eq("start"), payload.capture());
        assertEquals(0.015, payload.getValue().path("parameters").path("fixed_size").asDouble());
        assertEquals(new BigDecimal("0.01"), payload.getValue().path("lotSize").decimalValue());
        verify(gateway, never()).place(any());
    }

    @Test void customWorstCasePositionKeepsExistingHundredContractCap() {
        ObjectNode input = input().put("templateId", "adx-regime").put("unitVolume", 2);
        input.putObject("parameters").put("max_position", 51);
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.start(OWNER, input)).getStatusCode().value());
        verifyNoInteractions(history, runtime); verify(repository, never()).insert(any());
        verify(gateway, never()).place(any());
    }
    @Test void sameContractCannotStartAgainAcrossOwnersAndAnotherOwnerCannotStopIt() {
        SessionData first = service.start(OWNER, input());
        String other = UUID.randomUUID().toString();
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.start(OWNER, input())).getStatusCode().value());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.start(other, input())).getStatusCode().value());
        assertEquals(404, assertThrows(ResponseStatusException.class, () -> service.stop(other, first.sessionId())).getStatusCode().value());
        assertEquals("RUNNING", stored.get(first.sessionId()).status());
    }

    @Test void fiftyOneCompletedStrategiesRemainVisibleWithoutMixingOwners() {
        for (int index = 0; index < 51; index++) {
            SessionData session = service.start(OWNER, input());
            assertEquals("STOPPED", service.stop(OWNER, session.sessionId()).status());
        }
        String other = UUID.randomUUID().toString(); service.start(other, input());
        assertEquals(51, service.state(OWNER).sessions().size());
        assertEquals(1, service.state(other).sessions().size());
        assertEquals(52, stored.size()); assertEquals(1, repository.active().size());
        verify(gateway, never()).place(any());
    }

    @Test void stoppedResidualBlocksSameContractAndReconciliationKeepsPerSessionAttribution() {
        SessionData earlierFlat = service.start(OWNER, input());
        assertEquals("STOPPED", service.stop(OWNER, earlierFlat.sessionId()).status());
        ObjectNode intent = placeIntent(); startResponse.withArray("intents").add(intent);
        SessionData first = service.start(OWNER, input());
        ((ObjectNode) snapshot.path("orders").get(0)).put("status", "ALLTRADED").put("traded", 1);
        snapshot.withArray("positions").addObject().put("instId", "BTC-USDT-SWAP").put("marginMode", "isolated").put("volume", 1);
        SessionData stopped = service.stop(OWNER, first.sessionId());
        assertEquals("STOPPED", stopped.status());
        assertEquals("MATCHED", stopped.reconciliation().status());
        assertEquals(BigDecimal.ONE, stopped.reconciliation().sessionManagedNetContracts());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.start(OWNER, input())).getStatusCode().value());

        SessionData historical = service.state(OWNER).sessions().stream()
                .filter(session -> session.sessionId().equals(earlierFlat.sessionId())).findFirst().orElseThrow();
        assertEquals("ACCOUNT_INSTRUMENT", historical.reconciliation().scope());
        assertEquals(BigDecimal.ONE, historical.reconciliation().managedNetContracts());
        assertEquals(BigDecimal.ZERO, historical.reconciliation().sessionManagedNetContracts());
        assertEquals("0", historical.positionUnits().toString());
    }

    @Test void crossPositionBlocksIsolatedStartEvenWhenAggregateExchangeNetIsZero() {
        snapshot.withArray("positions").addObject().put("instId", "BTC-USDT-SWAP").put("marginMode", "cross").put("volume", 1);
        snapshot.withArray("positions").addObject().put("instId", "BTC-USDT-SWAP").put("marginMode", "isolated").put("volume", -1);
        ResponseStatusException failure = assertThrows(ResponseStatusException.class, () -> service.start(OWNER, input()));
        assertEquals(409, failure.getStatusCode().value());
        assertTrue(failure.getReason().contains("全仓"));
        verifyNoInteractions(runtime, history);
    }

    @Test void genuineExternalPositionDifferencePausesBeforeRuntimeAndBlocksNewStarts() {
        ObjectNode intent = placeIntent(); startResponse.withArray("intents").add(intent);
        service.start(OWNER, input());
        ((ObjectNode) snapshot.path("orders").get(0)).put("status", "ALLTRADED").put("traded", 1);
        snapshot.withArray("positions").addObject().put("instId", "BTC-USDT-SWAP").put("marginMode", "isolated").put("volume", new BigDecimal("1.5"));
        service.poll();
        verify(runtime, never()).live(eq("step"), any());
        assertTrue(stored.values().iterator().next().message().contains("净仓"));
        assertEquals(1, service.state(OWNER).sessions().getFirst().positionUnits().asInt());
        startResponse.withArray("intents").removeAll();
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.start(OWNER, input())).getStatusCode().value());
        assertEquals(1, stored.size());
    }

    @Test void manualFlatShowsActualZeroAndHistoricalOwnedFillWithoutReopeningOrReassigningTheManualTrade() {
        ObjectNode opening = placeIntent(); startResponse.withArray("intents").add(opening);
        SessionData started = service.start(OWNER, input());
        ObjectNode originalOrder = (ObjectNode) snapshot.path("orders").get(0);
        originalOrder.put("status", "ALLTRADED").put("traded", 1);
        snapshot.withArray("positions").addObject().put("instId", "BTC-USDT-SWAP").put("marginMode", "isolated").put("volume", 1);
        service.poll();
        clearInvocations(gateway, runtime, repository);

        // The user closes through OKX; the strategy's original fill must remain historical fact.
        snapshot.withArray("positions").removeAll();
        String manualClient = UUID.randomUUID().toString();
        snapshot.withArray("orders").addObject().put("orderId", "manual-flat")
                .put("clientOrderId", manualClient).put("instId", "BTC-USDT-SWAP")
                .put("direction", "SHORT").put("type", "MARKET").put("status", "ALLTRADED")
                .put("volume", 1).put("traded", 1);
        State current = service.state(OWNER);
        SessionData shown = current.sessions().getFirst();
        assertTrue(current.connection().path("connected").asBoolean());
        assertTrue(current.exchange().path("positions").isEmpty());
        assertEquals("EXTERNAL_CHANGE", shown.reconciliation().status());
        assertEquals(0, BigDecimal.ZERO.compareTo(shown.reconciliation().actualNetContracts()));
        assertEquals(0, BigDecimal.ONE.compareTo(shown.reconciliation().managedNetContracts()));
        assertEquals(0, BigDecimal.ONE.negate().compareTo(shown.reconciliation().differenceContracts()));
        assertEquals(0, BigDecimal.ONE.compareTo(shown.positionUnits().decimalValue()));
        assertEquals(1, shown.orders().size());
        assertEquals(1, shown.orders().getFirst().path("traded").asInt());
        assertEquals(opening.path("clientOrderId").asText(), shown.orders().getFirst().path("clientOrderId").asText());
        assertFalse(repository.owns(stored.get(started.sessionId()), manualClient));

        service.poll();
        verify(runtime, never()).live(eq("step"), any());
        verify(gateway, never()).place(any());
        verify(gateway, never()).cancel(anyString(), anyString());
        assertEquals(1, own.get(started.sessionId()).size());
        assertEquals(1, own.get(started.sessionId()).values().iterator().next().path("traded").asInt());
    }

    @Test void confirmingFlatRequiresTerminalSessionsAndPreservesHistoricalFillsWhileUnblockingStart() {
        startResponse.withArray("intents").add(placeIntent());
        SessionData started = service.start(OWNER, input());
        ((ObjectNode) snapshot.path("orders").get(0)).put("status", "ALLTRADED").put("traded", 1);
        assertFalse(service.state(OWNER).sessions().getFirst().reconciliation().canConfirmFlat());
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> service.confirmFlat(OWNER, "BTC-USDT-SWAP")).getStatusCode().value());
        verify(repository, never()).confirmFlat(anyString(), anyString(), anyList(), any());

        assertEquals("STOPPED", service.stop(OWNER, started.sessionId()).status());
        assertTrue(service.state(OWNER).sessions().getFirst().reconciliation().canConfirmFlat());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.start(OWNER, input())).getStatusCode().value());
        clearInvocations(gateway, runtime);

        var confirmed = service.confirmFlat(OWNER, "BTC-USDT-SWAP");
        assertEquals("MATCHED", confirmed.status());
        assertFalse(confirmed.canConfirmFlat());
        assertEquals("MATCHED", service.confirmFlat(OWNER, "BTC-USDT-SWAP").status());
        verify(gateway, never()).place(any());
        verify(gateway, never()).cancel(anyString(), anyString());
        verifyNoInteractions(runtime);
        SessionData archived = service.state(OWNER).sessions().getFirst();
        assertEquals("MATCHED", archived.reconciliation().status());
        assertEquals(0, archived.reconciliation().managedNetContracts().signum());
        assertEquals(1, archived.positionUnits().asInt());
        assertEquals(1, archived.orders().getFirst().path("traded").asInt());

        startResponse.withArray("intents").removeAll();
        assertEquals("RUNNING", service.start(OWNER, input()).status());
    }

    @Test void offsettingLegacyStrategiesCanEachArchiveOnlyTheirOwnLedger() {
        String other = UUID.randomUUID().toString();
        SessionData first = service.start(OWNER, input());
        service.stop(OWNER, first.sessionId());
        SessionData second = service.start(other, input());
        service.stop(other, second.sessionId());

        List<SessionData> historical = List.of(first, second);
        for (SessionData previous : historical) {
            ObjectNode fill = placeIntent().put("orderId", UUID.randomUUID().toString())
                    .put("direction", previous == first ? "LONG" : "SHORT")
                    .put("marginMode", "cross").put("status", "ALLTRADED").put("traded", 1);
            own.get(previous.sessionId()).put(fill.path("clientOrderId").asText(), fill);
            snapshot.withArray("orders").add(fill);
        }

        assertTrue(service.state(OWNER).sessions().getFirst().reconciliation().canConfirmFlat());
        assertEquals("EXTERNAL_CHANGE", service.confirmFlat(OWNER, "BTC-USDT-SWAP").status());
        assertNotNull(stored.get(first.sessionId()).flatReconciledAt());
        assertNull(stored.get(second.sessionId()).flatReconciledAt());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.start(OWNER, input())).getStatusCode().value());
        assertEquals("MATCHED", service.confirmFlat(other, "BTC-USDT-SWAP").status());
        assertEquals("RUNNING", service.start(OWNER, input()).status());
    }

    @Test void confirmingFlatRechecksOwnershipActualPositionAndPendingOrders() {
        startResponse.withArray("intents").add(placeIntent());
        SessionData started = service.start(OWNER, input());
        ((ObjectNode) snapshot.path("orders").get(0)).put("status", "ALLTRADED").put("traded", 1);
        assertEquals("STOPPED", service.stop(OWNER, started.sessionId()).status());
        assertTrue(service.state(OWNER).sessions().getFirst().reconciliation().canConfirmFlat());
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> service.confirmFlat(UUID.randomUUID().toString(), "BTC-USDT-SWAP")).getStatusCode().value());

        snapshot.withArray("positions").addObject().put("instId", "BTC-USDT-SWAP").put("marginMode", "isolated").put("volume", -1);
        assertFalse(service.state(OWNER).sessions().getFirst().reconciliation().canConfirmFlat());
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> service.confirmFlat(OWNER, "BTC-USDT-SWAP")).getStatusCode().value());

        snapshot.withArray("positions").removeAll();
        var externalPending = mapper.createArrayNode();
        externalPending.addObject().put("orderId", "manual").put("instId", "BTC-USDT-SWAP").put("status", "NOTTRADED");
        when(gateway.pendingOrders("BTC-USDT-SWAP")).thenReturn(externalPending);
        assertFalse(service.state(OWNER).sessions().getFirst().reconciliation().canConfirmFlat());
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> service.confirmFlat(OWNER, "BTC-USDT-SWAP")).getStatusCode().value());
        verify(repository, never()).confirmFlat(anyString(), anyString(), anyList(), any());
    }

    @Test void accountPositionSurvivesAnUnavailableOrderReconciliationRead() {
        service.start(OWNER, input());
        snapshot.withArray("positions").addObject().put("instId", "BTC-USDT-SWAP").put("marginMode", "isolated").put("volume", 2);
        when(gateway.pendingOrders("BTC-USDT-SWAP")).thenThrow(new OKXDemoGateway.TransientReadException("挂单读取暂不可用。"));
        State current = assertDoesNotThrow(() -> service.state(OWNER));
        assertTrue(current.connection().path("connected").asBoolean());
        assertEquals(50000, current.exchange().path("account").path("equity").asInt());
        assertEquals(2, current.exchange().path("positions").get(0).path("volume").asInt());
        assertEquals("UNAVAILABLE", current.sessions().getFirst().reconciliation().status());
        assertEquals(0, new BigDecimal("2").compareTo(current.sessions().getFirst().reconciliation().actualNetContracts()));
        verify(gateway, never()).place(any());
    }

    @Test void unavailableAccountDoesNotMisreportAnActualFlatPosition() {
        service.start(OWNER, input());
        when(gateway.state()).thenThrow(new OKXDemoGateway.TransientReadException("OKX HTTP 503。"));
        State current = service.state(OWNER);
        assertFalse(current.connection().path("connected").asBoolean());
        assertTrue(current.exchange().path("account").isNull());
        assertEquals("UNAVAILABLE", current.sessions().getFirst().reconciliation().status());
        assertNull(current.sessions().getFirst().reconciliation().actualNetContracts());
    }

    @Test void freshExchangeFillUpdatesLedgerOrdersAndReconciliationInTheSameStateResponse() {
        startResponse.withArray("intents").add(placeIntent());
        service.start(OWNER, input());
        ObjectNode newer = snapshot.deepCopy();
        ((ObjectNode) newer.path("orders").get(0)).put("status", "ALLTRADED").put("traded", 1);
        newer.withArray("positions").addObject().put("instId", "BTC-USDT-SWAP").put("marginMode", "isolated").put("volume", 1);
        when(gateway.state()).thenReturn(newer);

        SessionData shown = service.state(OWNER).sessions().getFirst();
        assertEquals(1, shown.orders().getFirst().path("traded").asInt());
        assertEquals("ALLTRADED", shown.orders().getFirst().path("status").asText());
        assertEquals(1, shown.positionUnits().asInt());
        assertEquals("MATCHED", shown.reconciliation().status());
        assertEquals(0, BigDecimal.ONE.compareTo(shown.reconciliation().actualNetContracts()));
        assertEquals(0, BigDecimal.ONE.compareTo(shown.reconciliation().managedNetContracts()));
        assertEquals(0, BigDecimal.ZERO.compareTo(shown.reconciliation().differenceContracts()));
    }

    @Test void stateKeepsItsSessionReadsUnderTheExecutionLockThenShowsTheNextCompletedPoll() throws Exception {
        SessionData started = service.start(OWNER, input());
        ((ObjectNode) stepResponse.path("runtime").path("variables")).put("latestSignal", 42);
        CountDownLatch firstRead = new CountDownLatch(1), releaseRead = new CountDownLatch(1);
        AtomicBoolean pauseOnce = new AtomicBoolean(true);
        when(repository.sessions(OWNER)).thenAnswer(call -> {
            List<Session> captured = stored.values().stream().filter(session -> session.accountId().equals(OWNER)).toList();
            if (pauseOnce.getAndSet(false)) {
                firstRead.countDown();
                assertTrue(releaseRead.await(5, TimeUnit.SECONDS));
            }
            return captured;
        });
        CompletableFuture<State> pending = CompletableFuture.supplyAsync(() -> service.state(OWNER));
        try {
            assertTrue(firstRead.await(5, TimeUnit.SECONDS));
            service.poll();
            verify(runtime, never()).live(eq("step"), any());
        } finally { releaseRead.countDown(); }
        assertEquals(started.sessionId(), pending.get(5, TimeUnit.SECONDS).sessions().getFirst().sessionId());
        service.poll();
        SessionData shown = service.state(OWNER).sessions().getFirst();
        assertEquals(started.sessionId(), shown.sessionId());
        assertEquals(42, shown.variables().path("latestSignal").asInt());
        assertEquals(NOW, shown.lastTickTime());
    }
    @Test void existingManualPositionAndPendingOrderPreventStrategyTakeover() {
        snapshot.withArray("positions").addObject().put("instId", "BTC-USDT-SWAP").put("marginMode", "isolated").put("volume", -1);
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.start(OWNER, input())).getStatusCode().value());
        snapshot.withArray("positions").removeAll();
        var pending = mapper.createArrayNode(); pending.addObject().put("orderId", "manual-pending").put("instId", "BTC-USDT-SWAP")
                .put("clientOrderId", UUID.randomUUID().toString()).put("status", "NOTTRADED").put("traded", 0);
        when(gateway.pendingOrders("BTC-USDT-SWAP")).thenReturn(pending);
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.start(OWNER, input())).getStatusCode().value());
        verifyNoInteractions(history, runtime); verify(repository, never()).insert(any());
    }
    @Test void unsupportedAccountModeAndIncorrectLotOrTickFailBeforeWarmup() {
        ((ObjectNode) snapshot.path("connection")).put("posMode", "long_short_mode");
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.start(OWNER, input())).getStatusCode().value());
        ((ObjectNode) snapshot.path("connection")).put("posMode", "net_mode").put("acctLv", "2");
        ObjectNode unit = input().put("unitVolume", new BigDecimal("0.015"));
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.start(OWNER, unit)).getStatusCode().value());
        ObjectNode tick = input().put("priceTick", new BigDecimal("0.01"));
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.start(OWNER, tick)).getStatusCode().value());
        verifyNoInteractions(history, runtime); verify(repository, never()).insert(any());
    }
    @Test void stopCancelsOnlyDurablyOwnedExchangeOrdersAndKeepsManualOrdersAndPositions() {
        ObjectNode intent = placeIntent(); startResponse.withArray("intents").add(intent);
        SessionData started = service.start(OWNER, input());
        String manual = UUID.randomUUID().toString(); snapshot.withArray("orders").addObject().put("orderId", "manual-" + manual)
                .put("instId", "BTC-USDT-SWAP").put("clientOrderId", manual).put("status", "NOTTRADED").put("traded", 0);
        snapshot.withArray("positions").addObject().put("instId", "BTC-USDT-SWAP").put("marginMode", "isolated").put("volume", 2);
        SessionData stopped = service.stop(OWNER, started.sessionId()); assertEquals("STOPPED", stopped.status());
        verify(gateway, times(1)).cancel("BTC-USDT-SWAP", intent.path("clientOrderId").asText());
        verify(gateway, never()).cancel("BTC-USDT-SWAP", manual);
        assertEquals(2, snapshot.path("positions").get(0).path("volume").asInt());
        assertEquals(1, stopped.orders().size()); assertEquals("CANCELLED", stopped.orders().getFirst().path("status").asText());
    }
    @Test void restartRecoveryOnlyMarksSessionsForCleanupAndDoesNotResumeOrSubmitOrders() {
        service.recoverAfterRestart(); verify(repository).recover(NOW); verifyNoInteractions(runtime, gateway, history);
    }
    @Test void positionMismatchWaitsWithoutCancellingThenResumesOnlyAfterLedgerMatches() {
        SessionData session = service.start(OWNER, input());
        snapshot.withArray("positions").addObject().put("instId", "BTC-USDT-SWAP").put("marginMode", "isolated").put("volume", 1);
        service.poll();
        assertEquals("RUNNING", stored.get(session.sessionId()).status());
        verify(runtime, never()).live(eq("step"), any());
        verify(gateway, never()).cancel(anyString(), anyString());
        snapshot.withArray("positions").removeAll();clockTime=NOW.plusSeconds(15);
        service.poll();verify(runtime).live(eq("step"), any());
    }
    @Test void authenticationFailureBeforeStepWaitsWithoutOrderMutations() {
        SessionData session=service.start(OWNER,input());
        when(gateway.state()).thenThrow(new com.stockvision.common.TransientReadException("认证失败（50101）。"));
        service.poll();assertEquals("RUNNING",stored.get(session.sessionId()).status());
        assertTrue(stored.get(session.sessionId()).message().contains("50101"));
        verify(runtime,never()).live(eq("step"),any());verify(gateway,never()).cancel(anyString(),anyString());
    }
    private Session recovering() {
        SessionData started=service.start(OWNER,input());Session s=stored.get(started.sessionId());
        repository.update(s.sessionId(),"RECOVERING",s.terminalStatus(),NOW,"重启核对",s.runtime(),s.lastBarTime(),s.lastTickTime());
        return stored.get(s.sessionId());
    }
    @Test void restartContinuesOnlyIdenticalLivingContextWithoutReplayingStartOrOrders() {
        Session s=recovering();
        ObjectNode context=response().put("sessionId",s.sessionId());context.set("runtime",s.runtime());
        when(runtime.liveState(s.sessionId())).thenReturn(context);
        service.poll();assertEquals("RUNNING",stored.get(s.sessionId()).status());
        verify(runtime,never()).live(eq("step"),any());verify(gateway,never()).place(any());
        service.poll();verify(runtime).live(eq("step"),any());verify(runtime,times(1)).live(eq("start"),any());
    }
    @Test void restartAcceptsLogDriftAndPersistsTheLivingLogWithoutOrders() {
        Session s = recovering();
        ObjectNode context = response().put("sessionId", s.sessionId());
        ObjectNode living = (ObjectNode) s.runtime().deepCopy();
        living.putArray("logs").add("diagnostic refreshed");
        context.set("runtime", living);
        when(runtime.liveState(s.sessionId())).thenReturn(context);
        service.poll();
        assertEquals("RUNNING", stored.get(s.sessionId()).status());
        assertEquals(living, stored.get(s.sessionId()).runtime());
        verify(runtime, never()).live(eq("step"), any());
        verify(gateway, never()).place(any());
    }
    @Test void legacyMinuteSessionIsStoppedWithoutReadingCandlesOrContinuingItsRuntime() {
        ObjectNode intent = placeIntent();
        startResponse.withArray("intents").add(intent);
        SessionData session = service.start(OWNER, input());
        Session saved = stored.get(session.sessionId());
        stored.put(saved.sessionId(), new Session(saved.sessionId(), saved.accountId(), saved.templateId(),
                saved.strategyName(), saved.instId(), "1m", saved.parameters(), saved.unitVolume(), saved.priceTick(),
                "RECOVERING", saved.terminalStatus(), saved.createdAt(), saved.updatedAt(), saved.lastBarTime(),
                saved.lastTickTime(), saved.message(), saved.runtime()));
        service.poll();
        Session stopped = stored.get(session.sessionId());
        assertEquals("ERROR", stopped.status());
        assertEquals("1m", stopped.bar());
        assertTrue(stopped.message().contains("已停用"));
        verify(runtime, never()).liveState(anyString());
        verify(runtime, never()).live(eq("step"), any());
        verify(history, never()).liveCandles(anyString(), anyString(), any());
        verify(gateway, times(1)).place(any());
        verify(gateway).cancel("BTC-USDT-SWAP", intent.path("clientOrderId").asText());
    }
    @Test void restartCannotResumeChangedOrMissingContext() {
        Session s=recovering();
        ObjectNode changed=response().put("sessionId",s.sessionId());changed.withObject("runtime").put("unexpected",true);
        when(runtime.liveState(s.sessionId())).thenReturn(changed);
        service.poll();assertEquals("ERROR",stored.get(s.sessionId()).status());
        verify(runtime,never()).live(eq("step"),any());verify(gateway,never()).place(any());
    }
    @Test void unavailableContextKeepsRecoveringAndCanBeManuallyStopped() {
        Session s=recovering();
        when(runtime.liveState(s.sessionId())).thenThrow(new com.stockvision.common.TransientReadException("暂时不可读"));
        service.poll();assertEquals("RECOVERING",stored.get(s.sessionId()).status());
        assertEquals("STOPPED",service.stop(OWNER,s.sessionId()).status());
    }
    @Test void duplicatePlaceCommandReadsOriginalOrderAndNeverPostsAgain() {
        ObjectNode intent=placeIntent();startResponse.withArray("intents").add(intent);
        service.start(OWNER,input());stepResponse.withArray("intents").add(intent);
        service.poll();verify(gateway,times(1)).place(any());
    }
    @Test void vanishedPythonSessionStopsAndCancelsOwnedOrdersWithoutAutomaticRestart() {
        ObjectNode intent = placeIntent(); startResponse.withArray("intents").add(intent);
        SessionData session = service.start(OWNER, input());
        when(runtime.live(eq("step"), any())).thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "策略运行实例已丢失。"));
        service.poll(); assertEquals("ERROR", stored.get(session.sessionId()).status());
        verify(gateway).cancel("BTC-USDT-SWAP", intent.path("clientOrderId").asText());
        service.poll(); verify(runtime, times(1)).live(eq("start"), any()); verify(runtime, times(1)).live(eq("step"), any());
    }
    @Test void staleTickerWaitsBeforeSubmittingAnyNewOrder() {
        SessionData session = service.start(OWNER, input());
        when(gateway.ticker(anyString())).thenReturn(mapper.createObjectNode().put("last", 60000).put("datetime", NOW.minusSeconds(31).toString()));
        stepResponse.withArray("intents").add(placeIntent()); service.poll();
        assertEquals("RUNNING", stored.get(session.sessionId()).status()); verify(runtime, never()).live(eq("step"), any()); verify(gateway, never()).place(any());
    }
    @Test void detectedManualOrderWaitsWithoutSteppingOrCancellingManualOrder() {
        SessionData session = service.start(OWNER, input());
        ObjectNode manual = placeIntent().put("orderId", "manual-pending").put("status", "NOTTRADED").put("traded", 0);
        snapshot.withArray("orders").add(manual);
        service.poll(); assertEquals("RUNNING", stored.get(session.sessionId()).status()); verify(gateway, never()).cancel(anyString(), anyString());
        verify(runtime,never()).live(eq("step"),any());
    }
    @Test void neverSubmittedCancelGetsConfirmedAbsenceWithoutTouchingSomeoneElsesOrder() {
        SessionData session = service.start(OWNER, input());
        stepResponse.withArray("intents").addObject().put("commandId", UUID.randomUUID().toString()).put("action", "CANCEL")
                .put("clientOrderId", UUID.randomUUID().toString());
        service.poll(); verify(gateway, never()).cancel(anyString(), anyString());
        ArgumentCaptor<JsonNode> ack = ArgumentCaptor.forClass(JsonNode.class); verify(runtime).live(eq("ack"), ack.capture());
        assertTrue(ack.getValue().path("feedback").get(0).path("absent").asBoolean());
        assertEquals("NOT_SUBMITTED", ack.getValue().path("feedback").get(0).path("absenceReason").asText());
        assertFalse(ack.getValue().path("feedback").get(0).has("order"));
        assertEquals("RUNNING", stored.get(session.sessionId()).status());
    }
    @Test void durableOwnershipIsRecordedBeforeExchangeSubmissionAndVolumeForwardedOnce() {
        ObjectNode intent = placeIntent().put("volume", new BigDecimal("2")); startResponse.withArray("intents").add(intent);
        service.start(OWNER, input().put("unitVolume", 2));
        org.mockito.InOrder order = inOrder(repository, gateway); order.verify(repository).own(any(), eq(intent.path("clientOrderId").asText()), eq(NOW)); order.verify(gateway).place(any());
        ArgumentCaptor<JsonNode> submitted = ArgumentCaptor.forClass(JsonNode.class); verify(gateway).place(submitted.capture());
        assertEquals(2, submitted.getValue().path("volume").asInt());
    }
    @Test void staleRuntimeMarketIntentDoesNotReserveOwnershipOrReachGatewayPlacement() {
        ObjectNode intent = placeIntent().put("type", "MARKET");
        startResponse.withArray("intents").add(intent);
        service.start(OWNER, input());

        ArgumentCaptor<JsonNode> ack = ArgumentCaptor.forClass(JsonNode.class);
        verify(runtime).live(eq("ack"), ack.capture());
        assertEquals("策略仅支持限价挂单。", ack.getValue().path("feedback").get(0).path("error").asText());
        verify(repository, never()).own(any(), anyString(), any());
        verify(gateway, never()).place(any());
    }
    @Test void failedCancellationStaysStoppingAndBlocksSameContractStart() {
        ObjectNode intent = placeIntent(); startResponse.withArray("intents").add(intent); SessionData started = service.start(OWNER, input());
        doThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "网络中断。")).when(gateway).cancel(anyString(), anyString());
        assertEquals("STOPPING", service.stop(OWNER, started.sessionId()).status());
        startResponse.withArray("intents").removeAll();
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.start(OWNER, input())).getStatusCode().value());
        JsonNode cancelled = ((ObjectNode) snapshot.path("orders").get(0)).put("status", "CANCELLED");
        doReturn(cancelled).when(gateway).cancel(anyString(), anyString()); service.poll();
        assertEquals("STOPPED", stored.get(started.sessionId()).status());
    }
    @Test void knownOpenOrderMissingFromLimitedAccountSnapshotIsReconciledByItsOwnClientId() {
        ObjectNode intent = placeIntent(); startResponse.withArray("intents").add(intent); SessionData session = service.start(OWNER, input());
        JsonNode ownOrder = snapshot.path("orders").get(0).deepCopy(); snapshot.withArray("orders").removeAll();
        doReturn(ownOrder).when(gateway).order("BTC-USDT-SWAP", intent.path("clientOrderId").asText());
        service.poll(); assertEquals("RUNNING", stored.get(session.sessionId()).status());
        ArgumentCaptor<JsonNode> payload = ArgumentCaptor.forClass(JsonNode.class); verify(runtime).live(eq("step"), payload.capture());
        assertEquals(intent.path("clientOrderId").asText(), payload.getValue().path("snapshot").path("orders").get(0).path("clientOrderId").asText());
    }
    @Test void historyGapStopsBeforeCallingRuntimeOrSubmittingSignals() {
        SessionData session = service.start(OWNER, input());
        when(history.liveCandles(anyString(), anyString(), any())).thenThrow(new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "K 线缺口。"));
        service.poll(); assertEquals("ERROR", stored.get(session.sessionId()).status()); verify(runtime, never()).live(eq("step"), any()); verify(gateway, never()).place(any());
    }
    @Test void transientReadKeepsRuntimeAndOrdersAndAutomaticallyRecoversWithBackoff() {
        SessionData session = service.start(OWNER, input());
        when(gateway.state()).thenThrow(new OKXDemoGateway.TransientReadException("网络短暂失败。"));
        service.poll();
        assertEquals("RUNNING", stored.get(session.sessionId()).status());
        assertTrue(stored.get(session.sessionId()).message().contains("15 秒"));
        clearInvocations(gateway, runtime);
        service.poll(); verify(gateway, never()).state();
        clockTime = NOW.plusSeconds(15); service.poll();
        assertTrue(stored.get(session.sessionId()).message().contains("30 秒"));
        verify(runtime, never()).live(anyString(), any()); verify(gateway, never()).cancel(anyString(), anyString());
        clockTime = NOW.plusSeconds(45);
        service.poll();
        assertTrue(stored.get(session.sessionId()).message().contains("60 秒"));
        doReturn(snapshot).when(gateway).state();
        clockTime = NOW.plusSeconds(105);
        ((ObjectNode) gateway.ticker("BTC-USDT-SWAP")).put("datetime", clockTime.toString());
        service.poll();
        assertEquals("RUNNING", stored.get(session.sessionId()).status());
        verify(runtime).live(eq("step"), any());
    }
    @Test void publicHistoryTransportFailureWaitsWithoutAdvancingTheEngine() {
        SessionData session = service.start(OWNER, input());
        when(history.liveCandles(anyString(), anyString(), any())).thenThrow(new com.stockvision.common.TransientReadException("行情读取失败。"));
        service.poll();
        assertEquals("RUNNING", stored.get(session.sessionId()).status());
        verify(runtime, never()).live(eq("step"), any());
        verify(gateway, never()).cancel(anyString(), anyString());
    }
    @Test void transientExceptionAfterRuntimeStepMustNotReplayPotentialOrders() {
        SessionData session = service.start(OWNER, input());
        when(runtime.live(eq("step"), any())).thenThrow(new OKXDemoGateway.TransientReadException("结果不确定。"));
        service.poll();
        assertNotEquals("RUNNING", stored.get(session.sessionId()).status());
    }
    @Test void passiveExecutionPriceIsPersistedBeforePostingWithoutChangingTheSignalPrice() {
        ObjectNode intent = placeIntent().put("price", 61000);
        startResponse.withArray("intents").add(intent);
        service.start(OWNER, input());
        JsonNode saved = savedIntents.get(intent.path("clientOrderId").asText());
        assertEquals(61000, saved.path("price").asInt());
        assertEquals(59999, saved.path("exchangePrice").asInt());
        assertTrue(saved.path("postOnly").asBoolean());
        verify(gateway).place(saved);
    }

    @Test void aCycleSubmitsAtMostOnePlacementBeforeRecheckingTheAccount() {
        for (int index = 0; index < 25; index++) startResponse.withArray("intents").add(placeIntent());
        service.start(OWNER, input()); verify(gateway, times(1)).place(any());
    }
    @Test void delayedPositionSnapshotBetweenPlacementsWaitsAndDrainsOutboxWithoutReplayingStep() {
        SessionData session=service.start(OWNER,input());
        ObjectNode first=placeIntent(),second=placeIntent();
        stepResponse.withArray("intents").add(first).add(second);
        ObjectNode remaining=response();remaining.withArray("intents").add(second);
        when(runtime.live(eq("ack"),any())).thenReturn(remaining,response());
        when(runtime.liveState(session.sessionId())).thenReturn(remaining);
        doAnswer(call->{JsonNode intent=call.getArgument(0);ObjectNode order=intent.deepCopy();
            order.put("orderId",UUID.randomUUID().toString()).put("status","ALLTRADED").put("traded",1);
            snapshot.withArray("orders").add(order);return order;}).when(gateway).place(any());
        service.poll();verify(gateway,times(1)).place(any());
        service.poll();assertEquals("RUNNING",stored.get(session.sessionId()).status());
        verify(gateway,times(1)).place(any());verify(gateway,never()).cancel(anyString(),anyString());
        snapshot.withArray("positions").addObject().put("instId","BTC-USDT-SWAP").put("marginMode", "isolated").put("volume",1);
        clockTime=NOW.plusSeconds(15);service.poll();
        verify(gateway,times(2)).place(any());verify(runtime,times(1)).live(eq("step"),any());
        assertEquals("RUNNING",stored.get(session.sessionId()).status());
    }
    @Test void unavailableExchangeStateStillReturnsConnectionAndOwnerSessionHistory() {
        when(gateway.state()).thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "模拟盘凭据无效。"));
        State state = service.state(OWNER); assertFalse(state.connection().path("connected").asBoolean());
        assertTrue(state.exchange().path("account").isNull()); assertEquals("模拟盘凭据无效。", state.connection().path("message").asText());
    }
    @Test void positionCreatedDuringHistoryWarmupIsDetectedBeforeTheRuntimeCanStart() {
        ObjectNode changed = snapshot.deepCopy(); changed.withArray("positions").addObject().put("instId", "BTC-USDT-SWAP").put("marginMode", "isolated").put("volume", 1);
        doReturn(snapshot, changed, changed).when(gateway).state();
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.start(OWNER, input())).getStatusCode().value());
        verify(runtime, never()).live(eq("start"), any()); verify(gateway, never()).place(any());
        assertEquals("ERROR", stored.values().iterator().next().status());
    }
    @Test void newMinuteOnlyTemplatesAreRejectedBeforeAnyAccountRequest() {
        for (String template : List.of("king-keltner", "multi-signal", "multi-timeframe")) {
            ObjectNode retired = input().put("templateId", template);
            assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.start(OWNER, retired)).getStatusCode().value());
        }
        verifyNoInteractions(gateway, history, runtime);
        verify(repository, never()).insert(any());
    }
    @Test void combinedTurtleExitCannotExceedTheOneHundredContractOrderLimit() {
        ObjectNode turtle = input().put("templateId", "turtle-signal").put("unitVolume", 26);
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.start(OWNER, turtle)).getStatusCode().value());
        verifyNoInteractions(history, runtime); verify(repository, never()).insert(any());
    }
    @Test void suspendedRuntimeCursorDoesNotSkipBarsThatHaveNotBeenConsumed() {
        SessionData session = service.start(OWNER, input()); Instant newBar = LAST.plusSeconds(900);
        var newCandles = mapper.createArrayNode(); newCandles.addObject().put("datetime", newBar.toString());
        when(history.liveCandles(anyString(), anyString(), any())).thenReturn(newCandles);
        ((ObjectNode) stepResponse.path("runtime")).put("lastBarTime", LAST.toString()).putNull("lastTickTime");
        stepResponse.put("message", "账户持仓正在核对，暂不发送新委托。");
        service.poll(); Session saved = stored.get(session.sessionId());
        assertEquals(LAST, saved.lastBarTime()); assertNull(saved.lastTickTime()); assertTrue(saved.message().contains("正在核对"));
        service.poll(); verify(history, times(2)).liveCandles("BTC-USDT-SWAP", "15m", LAST);
    }
    @Test void failedRuntimeCanStillAcknowledgeItsOwnCancellationOutbox() {
        ObjectNode intent = placeIntent(); startResponse.withArray("intents").add(intent); SessionData session = service.start(OWNER, input());
        ObjectNode stopped = response().put("status", "ERROR").put("message", "策略已停止。");
        stopped.withArray("intents").addObject().put("commandId", UUID.randomUUID().toString()).put("action", "CANCEL").put("clientOrderId", intent.path("clientOrderId").asText());
        doReturn(stopped).when(runtime).live(eq("stop"), any());
        service.stop(OWNER, session.sessionId()); verify(runtime, times(2)).live(eq("ack"), any());
        assertEquals("STOPPED", stored.get(session.sessionId()).status());
    }
    @Test void uncertainPostFollowedByFirst404KeepsStoppingThenCancelsTheLaterVisibleOrder() {
        ObjectNode intent = placeIntent(); startResponse.withArray("intents").add(intent);
        doThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "下单连接中断。")).when(gateway).place(any());
        assertThrows(ResponseStatusException.class, () -> service.start(OWNER, input()));
        Session waiting = stored.values().iterator().next(); assertEquals("STOPPING", waiting.status());
        verify(repository).uncertainAttempt(any(), eq(intent.path("clientOrderId").asText()), eq(NOW));
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.start(OWNER, input())).getStatusCode().value());
        ObjectNode actual = intent.deepCopy().put("orderId", "actual-okx-order").put("status", "NOTTRADED").put("traded", 0);
        snapshot.withArray("orders").add(actual); clockTime = NOW.plusSeconds(11); service.poll();
        assertEquals("ERROR", stored.get(waiting.sessionId()).status());
        verify(gateway).cancel("BTC-USDT-SWAP", intent.path("clientOrderId").asText());
        verify(gateway, times(1)).place(any()); assertEquals("CANCELLED", own.get(waiting.sessionId()).get(intent.path("clientOrderId").asText()).path("status").asText());
    }
    @Test void confirmedMissingOwnedCancelAfterGraceUsesAbsenceReceiptWithoutInventingAnOrder() {
        ObjectNode intent = placeIntent(); startResponse.withArray("intents").add(intent); service.start(OWNER, input());
        snapshot.withArray("orders").removeAll(); clockTime = NOW.plusSeconds(11);
        stepResponse.withArray("intents").addObject().put("commandId", UUID.randomUUID().toString()).put("action", "CANCEL")
                .put("clientOrderId", intent.path("clientOrderId").asText()); service.poll();
        ArgumentCaptor<JsonNode> ack = ArgumentCaptor.forClass(JsonNode.class); verify(runtime, times(2)).live(eq("ack"), ack.capture());
        JsonNode feedback = ack.getAllValues().getLast().path("feedback").get(0);
        assertEquals("EXCHANGE_NOT_FOUND", feedback.path("absenceReason").asText()); assertTrue(feedback.path("absent").asBoolean());
        assertEquals(intent.path("clientOrderId").asText(), feedback.path("clientOrderId").asText()); assertFalse(feedback.has("order"));
    }
    @Test void placement404IsAnErrorAndNeverAnAbsenceReceipt() {
        ObjectNode intent = placeIntent(); startResponse.withArray("intents").add(intent);
        doThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "下单状态未知。")).when(gateway).place(any()); service.start(OWNER, input());
        ArgumentCaptor<JsonNode> ack = ArgumentCaptor.forClass(JsonNode.class); verify(runtime).live(eq("ack"), ack.capture());
        JsonNode feedback = ack.getValue().path("feedback").get(0); assertTrue(feedback.has("error")); assertFalse(feedback.has("absent"));
    }
    @Test void cleanupAcknowledgesUnsubmittedCancelCommandsBeyondTheTwentyActionCycleLimit() {
        List<ObjectNode> places = new ArrayList<>();
        for (int index = 0; index < 25; index++) { ObjectNode place = placeIntent(); places.add(place); startResponse.withArray("intents").add(place); }
        SessionData session = service.start(OWNER, input());
        ObjectNode stopping = response().put("status", "STOPPING");
        for (ObjectNode place : places) stopping.withArray("intents").addObject().put("commandId", UUID.randomUUID().toString())
                .put("action", "CANCEL").put("clientOrderId", place.path("clientOrderId").asText());
        doReturn(stopping).when(runtime).live(eq("stop"), any());
        doAnswer(call -> {
            JsonNode request = call.getArgument(1); Set<String> acknowledged = new java.util.HashSet<>();
            for (JsonNode item : request.path("feedback")) acknowledged.add(item.path("commandId").asText());
            ObjectNode next = stopping.deepCopy(); next.withArray("intents").removeAll();
            for (JsonNode command : stopping.path("intents")) if (!acknowledged.contains(command.path("commandId").asText())) next.withArray("intents").add(command);
            stopping.withArray("intents").removeAll(); for (JsonNode command : next.path("intents")) stopping.withArray("intents").add(command);
            if (next.path("intents").isEmpty()) next.put("status", "STOPPED"); return next;
        }).when(runtime).live(eq("ack"), any());
        assertEquals("STOPPED", service.stop(OWNER, session.sessionId()).status());
        verify(gateway, times(1)).cancel(anyString(), anyString()); assertEquals(1, service.state(OWNER).sessions().getFirst().orders().size());
        ArgumentCaptor<JsonNode> ack = ArgumentCaptor.forClass(JsonNode.class); verify(runtime, times(3)).live(eq("ack"), ack.capture());
        JsonNode finalFeedback = ack.getAllValues().getLast().path("feedback"); assertEquals(5, finalFeedback.size());
        for (JsonNode receipt : finalFeedback) assertEquals("NOT_SUBMITTED", receipt.path("absenceReason").asText());
    }

    @Test void notionalStartStoresAndSendsConvertedUnitsNotDollars() {
        ObjectNode metadata = ((ObjectNode) gateway.instrument("BTC-USDT-SWAP")).put("ctVal", "0.01").put("ctValCcy", "BTC");
        when(gateway.instrument("BTC-USDT-SWAP")).thenReturn(metadata);
        ((ObjectNode) gateway.ticker("BTC-USDT-SWAP")).put("instId", "BTC-USDT-SWAP");
        ObjectNode request = input(); request.remove("unitVolume"); request.put("unitNotionalUsdt", 100);
        SessionData result = service.start(OWNER, request);
        assertEquals(0, new BigDecimal("0.16").compareTo(stored.get(result.sessionId()).unitVolume()));
        ArgumentCaptor<JsonNode> payload = ArgumentCaptor.forClass(JsonNode.class);
        verify(runtime).live(eq("start"), payload.capture());
        assertEquals(0, new BigDecimal("0.16").compareTo(payload.getValue().path("unitVolume").decimalValue()));
        assertFalse(payload.getValue().has("unitNotionalUsdt"));
        verify(gateway, times(2)).isolatedLeverage("BTC-USDT-SWAP");
        verify(gateway, never()).setIsolatedLeverage(anyString(), any());
    }
    @Test void confirmsNewIsolatedLeverageAfterWarmupAndBeforeSubmittingAnyOrder() {
        String symbol = "BTC-USDT-SWAP";
        when(gateway.isolatedLeverage(symbol)).thenReturn(BigDecimal.valueOf(3), BigDecimal.valueOf(2));
        startResponse.withArray("intents").add(placeIntent());
        assertEquals("RUNNING", service.start(OWNER, input().put("leverage", 2)).status());
        var sequence = inOrder(runtime, gateway);
        sequence.verify(runtime).live(eq("start"), argThat(payload -> !payload.has("leverage")));
        sequence.verify(gateway).isolatedLeverage(symbol);
        sequence.verify(gateway).setIsolatedLeverage(symbol, BigDecimal.valueOf(2));
        sequence.verify(gateway, times(2)).isolatedLeverage(symbol);
        sequence.verify(gateway).place(any());
    }
    @Test void inheritedLeverageOverTwentyBlocksStartupBeforeCreatingSession() {
        when(gateway.isolatedLeverage("BTC-USDT-SWAP")).thenReturn(BigDecimal.valueOf(100));
        ResponseStatusException error = assertThrows(ResponseStatusException.class, () -> service.start(OWNER, input()));
        assertEquals(409, error.getStatusCode().value());
        assertTrue(error.getReason().contains("100 倍"));
        verify(repository, never()).insert(any());
        verifyNoInteractions(runtime);
        verify(gateway, never()).setIsolatedLeverage(anyString(), any());
        verify(gateway, never()).place(any());
    }
    @Test void inheritedLeverageIsCheckedAgainAfterWarmup() {
        when(gateway.isolatedLeverage("BTC-USDT-SWAP")).thenReturn(BigDecimal.valueOf(20), BigDecimal.valueOf(100));
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.start(OWNER, input())).getStatusCode().value());
        verify(runtime, never()).live(eq("start"), any());
        verify(gateway, never()).place(any());
    }
    @Test void rejectsUnsentOpenAndStillRoutesOwnedReduceOnlyClose() {
        when(gateway.isolatedLeverage("BTC-USDT-SWAP")).thenReturn(BigDecimal.valueOf(20));
        startResponse.withArray("intents").add(placeIntent());
        SessionData started = service.start(OWNER, input());
        ((ObjectNode) snapshot.path("orders").get(0)).put("status", "ALLTRADED").put("traded", 1);
        snapshot.withArray("positions").addObject().put("instId", "BTC-USDT-SWAP").put("marginMode", "isolated").put("volume", 1);
        ObjectNode opening = placeIntent();
        ObjectNode closing = placeIntent().put("direction", "SHORT").put("offset", "CLOSE").put("price", 60010);
        stepResponse.withArray("intents").add(opening).add(closing);
        when(gateway.isolatedLeverage("BTC-USDT-SWAP")).thenReturn(BigDecimal.valueOf(100));
        clearInvocations(gateway, runtime, repository);

        service.poll();

        verify(gateway).isolatedLeverage("BTC-USDT-SWAP");
        verify(gateway).place(argThat(order -> order.path("clientOrderId").equals(closing.path("clientOrderId"))
                && order.path("exchangeReduceOnly").asBoolean()));
        verify(repository, never()).own(any(), eq(opening.path("clientOrderId").asText()), any());
        verify(runtime).live(eq("ack"), argThat(payload -> {
            JsonNode order = payload.path("feedback").get(0).path("order");
            return order.path("clientOrderId").equals(opening.path("clientOrderId"))
                    && "REJECTED".equals(order.path("status").asText()) && order.path("traded").asInt(-1) == 0;
        }));
        assertEquals("RUNNING", stored.get(started.sessionId()).status());
        assertTrue(stored.get(started.sessionId()).message().contains("100 倍"));
    }
    @Test void unreadableLeverageRejectsOpenWithoutStoppingRunningSession() {
        SessionData started = service.start(OWNER, input());
        stepResponse.withArray("intents").add(placeIntent());
        when(gateway.isolatedLeverage("BTC-USDT-SWAP")).thenThrow(new OkxTradingGateway.TransientReadException("逐仓杠杆暂不可用。"));

        service.poll();

        verify(gateway, never()).place(any());
        verify(repository, never()).own(any(), anyString(), any());
        assertEquals("RUNNING", stored.get(started.sessionId()).status());
        assertTrue(stored.get(started.sessionId()).message().contains("已拦截新开仓"));
    }
    @Test void identicalLeverageDoesNotRewriteAccountSettings() {
        when(gateway.isolatedLeverage("BTC-USDT-SWAP")).thenReturn(BigDecimal.valueOf(3));
        assertEquals("RUNNING", service.start(OWNER, input().put("leverage", 3)).status());
        verify(gateway, never()).setIsolatedLeverage(anyString(), any());
    }
    @Test void orderAppearingDuringWarmupBlocksLeverageChangeAndStrategyOrders() {
        var empty = mapper.createArrayNode();
        var pending = mapper.createArrayNode();
        pending.add(placeIntent().put("orderId", "external-order").put("status", "NOTTRADED").put("marginMode", "isolated"));
        when(gateway.pendingOrders("BTC-USDT-SWAP")).thenReturn(empty, empty, pending);
        when(gateway.isolatedLeverage("BTC-USDT-SWAP")).thenReturn(BigDecimal.valueOf(3));
        startResponse.withArray("intents").add(placeIntent());
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> service.start(OWNER, input().put("leverage", 2))).getStatusCode().value());
        verify(gateway, never()).setIsolatedLeverage(anyString(), any());
        verify(gateway, never()).place(any());
        verify(gateway, never()).cancel(anyString(), anyString());
    }
    @Test void unconfirmedAdjustmentCannotSubmitOrders() {
        when(gateway.isolatedLeverage("BTC-USDT-SWAP")).thenReturn(BigDecimal.valueOf(3));
        startResponse.withArray("intents").add(placeIntent());
        assertEquals(502, assertThrows(ResponseStatusException.class,
                () -> service.start(OWNER, input().put("leverage", 2))).getStatusCode().value());
        verify(gateway).setIsolatedLeverage("BTC-USDT-SWAP", BigDecimal.valueOf(2));
        verify(gateway, never()).place(any());
    }
    @ParameterizedTest
    @ValueSource(strings = {"zscore-reversion", "adx-regime", "dual-thrust"})
    void retiredBtcFourHourTemplateCannotCreateANewSession(String id) {
        var selected = input().put("templateId", id);
        var retired = assertThrows(ResponseStatusException.class,
                () -> service.start(OWNER, selected.deepCopy().put("bar", "4H")));
        assertEquals(422, retired.getStatusCode().value());
        assertTrue(retired.getReason().contains("下架"));
        verifyNoInteractions(repository, history, runtime, gateway);
        assertDoesNotThrow(() -> QuantStrategyAvailability.requireSelectable(
                QuantLiveRequest.parse(selected, mapper).history()));
        assertDoesNotThrow(() -> QuantStrategyAvailability.requireSelectable(
                QuantLiveRequest.parse(selected.put("instId", "XAU-USDT-SWAP").put("bar", "4H"), mapper).history()));
    }

    @Test void sameDemoContractRunsTwoTemplatesAndSkipsTheOppositeOpening() {
        startResponse.withArray("intents").add(placeIntent());
        var longRun = service.start(OWNER, input());
        startResponse.withArray("intents").removeAll().add(placeIntent().put("direction", "SHORT").put("price", 60010));
        var shortRun = service.start(OWNER, input().put("templateId", "ema-cross"));
        assertEquals("RUNNING", longRun.status());
        assertEquals("RUNNING", shortRun.status());
        assertNotEquals(longRun.sessionId(), shortRun.sessionId());
        verify(gateway, times(1)).place(any());
        verify(runtime).live(eq("ack"), argThat(body -> body.path("sessionId").asText().equals(shortRun.sessionId())
                && body.path("feedback").get(0).path("skippedReason").asText().contains("反向")));
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.start(OWNER,
                input().put("templateId", "rsi-trend-pullback"))).getStatusCode().value());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.start(OWNER, input())).getStatusCode().value());
    }

    private ObjectNode input() { return mapper.createObjectNode().put("templateId", "double-ma").put("instId", "BTC-USDT-SWAP").put("bar", "15m").put("unitVolume", 1).put("priceTick", new BigDecimal("0.1")); }
    private ObjectNode response() { ObjectNode result = mapper.createObjectNode().put("status", "RUNNING"); result.putArray("intents"); result.putObject("runtime").putObject("variables").put("pos", 0); return result; }
    private ObjectNode placeIntent() { return mapper.createObjectNode().put("commandId", UUID.randomUUID().toString()).put("clientOrderId", UUID.randomUUID().toString()).put("instId", "BTC-USDT-SWAP").put("action", "PLACE").put("direction", "LONG").put("offset", "OPEN").put("type", "LIMIT").put("volume", 1).put("price", 59990); }
}
