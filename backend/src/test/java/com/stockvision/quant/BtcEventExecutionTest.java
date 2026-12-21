package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static com.stockvision.quant.QuantLiveModels.Session;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.crypto.Candle;
import java.math.BigDecimal;
import java.time.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class BtcEventExecutionTest {
    final ObjectMapper m=new ObjectMapper();
    final QuantLiveRepository db=mock(QuantLiveRepository.class);
    final OKXDemoGateway gw=mock(OKXDemoGateway.class);
    final QuantTradingService history=mock(QuantTradingService.class);
    final QuantLivePortfolio pf=mock(QuantLivePortfolio.class);
    final Instant close=Instant.parse("2026-10-08T12:15:00Z");
    final Instant now=close.plusSeconds(20);
    final Clock clock=Clock.fixed(now, ZoneOffset.UTC);
    final BtcEventExecution engine=new BtcEventExecution(db,history,gw,pf,clock,m);
    final String symbol="BTC-USDT-SWAP";
    final String account="0f7b9cc2-eb8a-4c02-a418-78ca8c876000";
    final BtcEventAutomation.Config cfg=new BtcEventAutomation.Config(account,true,close.minusSeconds(7200),
            BigDecimal.TEN,BigDecimal.valueOf(3),BigDecimal.valueOf(2));
    final JsonNode spec=m.createObjectNode().put("instId",symbol).put("ctType","linear").put("settleCcy","USDT")
            .put("ctValCcy","BTC").put("ctVal",0.01).put("lotSz",0.01).put("minSz",0.01).put("tickSz",0.1);
    Session observe(String status,String direction) {
        var report=m.createObjectNode().put("instId",symbol).put("waitBars15m",96);
        report.putArray("events").addObject().put("event_id","evt-42").put("direction",direction).put("status",status)
                .put("breakout_close_bjt",close.minusSeconds(900).toString()).put("resolved_bjt",close.toString()).put("retest_seen_bjt",close.toString());
        when(gw.instrument(symbol)).thenReturn(spec);
        engine.observe(cfg,report); engine.ready();
        var cap=ArgumentCaptor.forClass(Session.class); verify(db).insert(cap.capture());
        return cap.getValue();
    }
    @Test void waitingExpiryAndConflictDoNotSubmit() {
        var s=observe("expired","short"); engine.tick(s);
        verify(db).update(eq(s.sessionId()),eq("STOPPED"),any(),any(),any(),any(),any(),any());
        verify(gw,never()).eventEntry(any());
    }
    @Test void confirmedShortUsesObservedExtremeAndNativeProtectionAndDoesNotReplay() {
        var s=observe("confirmed","short");
        var candle=new Candle(close.minusSeconds(900).toString(),bd("103"),bd("104"),bd("99"),bd("100"),"1","100",true);
        when(history.confirmedWindow(eq(symbol),eq("15m"),anyLong(),anyLong())).thenReturn(List.of(candle));
        var snapshot=m.createObjectNode(); snapshot.putObject("connection").put("connected",true);snapshot.putArray("positions");
        when(gw.state()).thenReturn(snapshot);when(gw.isolatedLeverage(symbol)).thenReturn(bd("3"));
        when(gw.ticker(symbol)).thenReturn(m.createObjectNode().put("datetime",now.toString()).put("last",100)
                .put("askPrice",101).put("bidPrice",100).put("instId",symbol));
        when(pf.route(any(),any(),any())).thenAnswer(a->a.getArgument(1));
        engine.tick(s);
        var captured=ArgumentCaptor.forClass(JsonNode.class);
        verify(gw).eventEntry(captured.capture());
        var intent=captured.getValue();
        assertEquals(0,bd("104.1").compareTo(intent.path("stopPrice").decimalValue()));
        assertEquals(0,bd("91.8").compareTo(intent.path("targetPrice").decimalValue()));
        assertEquals(0,bd("30").compareTo(intent.path("volume").decimalValue()));
        assertEquals("FOK_ENTRY",intent.path("executionPolicy").asText());
        assertEquals("ARRIVAL_BOOK",intent.at("/costReference/source").asText());
        assertEquals(0,bd("100").compareTo(intent.at("/costReference/bid").decimalValue()));
        assertEquals(0,bd("101").compareTo(intent.at("/costReference/ask").decimalValue()));
        when(db.protection(account)).thenReturn(activeProtection());
        String client=intent.path("clientOrderId").asText();
        when(db.owns(s,client)).thenReturn(true);
        var order=m.createObjectNode().put("status","ALLTRADED").put("volume",30).put("traded",30).put("averageFillPrice",100.2);
        when(db.links(s)).thenReturn(List.of(new QuantLiveRepository.Owned(client,order,now,intent)));
        var algo=m.createObjectNode().put("instId",symbol).put("side","buy").put("sz","30").put("state","live").put("tpTriggerPx","91.8");
        when(gw.eventAlgo(anyString())).thenReturn(algo);
        engine.tick(s);
        verify(gw).updateEventTarget(eq(symbol),anyString(),eq(bd("92.4")));
        algo.put("state","effective").put("ordId","456");
        when(gw.eventChild(eq(symbol),eq("456"),anyString())).thenReturn(m.createObjectNode().put("direction","LONG").put("status","ALLTRADED"));
        engine.tick(s);
        verify(db).recordEventChild(eq(s),any(),eq(now));
        verify(db).update(eq(s.sessionId()),eq("FLATTENING"),any(),any(),any(),any(),any(),any());
        verify(gw,times(1)).eventEntry(any());
    }
    @Test void activeProtectionSkipsNewEventSessionsAndRejectsUnsentOpeningWhileExistingManagementContinues() {
        var s=observe("confirmed","short");
        when(db.protection(account)).thenReturn(activeProtection());
        var report=m.createObjectNode().put("instId",symbol).put("waitBars15m",96);
        report.putArray("events").addObject().put("event_id","evt-43").put("direction","long").put("status","confirmed")
                .put("breakout_close_bjt",close.minusSeconds(800).toString()).put("resolved_bjt",close.toString())
                .put("retest_seen_bjt",close.toString());
        engine.observe(cfg,report);
        verify(db,times(1)).insert(any());

        engine.tick(s);
        verify(db).recordRejected(eq(s),any(),contains("紧急风险保护已启用"));
        verify(db).update(eq(s.sessionId()),eq("STOPPED"),any(),any(),any(),any(),any(),any());
        verify(gw,never()).eventEntry(any());
    }

    @Test void riskAdmissionRejectsEventOpeningBeforeEventEntry() {
        var captured = new java.util.ArrayList<QuantRiskProposal>();
        QuantLiveService live = mock(QuantLiveService.class);
        QuantSafetyService safety = new QuantSafetyService(live, mock(QuantEmergencyService.class),
                mock(QuantIncomeService.class), db, m, OkxTradingEnvironment.DEMO, clock);
        QuantRiskGate gate = (accountId, snapshot, proposal) -> {
            captured.add(proposal);
            safety.requireNewRisk(accountId, snapshot, proposal);
        };
        var gated = new BtcEventExecution(db, history, gw, pf, clock, m, gate);
        var report = m.createObjectNode().put("instId", symbol).put("waitBars15m", 96);
        report.putArray("events").addObject().put("event_id", "evt-risk").put("direction", "short")
                .put("status", "confirmed").put("breakout_close_bjt", close.minusSeconds(900).toString())
                .put("resolved_bjt", close.toString()).put("retest_seen_bjt", close.toString());
        when(gw.instrument(symbol)).thenReturn(spec);
        gated.observe(cfg, report);
        gated.ready();
        var sessionCapture = ArgumentCaptor.forClass(Session.class);
        verify(db).insert(sessionCapture.capture());
        var s = sessionCapture.getValue();
        var candle = new Candle(close.minusSeconds(900).toString(), bd("103"), bd("104"),
                bd("99"), bd("100"), "1", "100", true);
        when(history.confirmedWindow(eq(symbol), eq("15m"), anyLong(), anyLong())).thenReturn(List.of(candle));
        var snapshot = m.createObjectNode();
        snapshot.putObject("connection").put("connected", true).put("environment", "DEMO");
        snapshot.putObject("account").put("equity", 200).put("available", 50);
        snapshot.putArray("positions");
        snapshot.putArray("orders");
        when(db.accountOwned(account)).thenReturn(List.of());
        when(live.riskState(eq(account), same(snapshot), any())).thenReturn(
                new QuantLiveModels.State(List.of(), snapshot, snapshot, snapshot.path("connection"),
                        List.of(spec), 5, now));
        when(gw.state()).thenReturn(snapshot);
        when(gw.isolatedLeverage(symbol)).thenReturn(bd("3"));
        when(gw.ticker(symbol)).thenReturn(m.createObjectNode().put("datetime", now.toString()).put("last", 100)
                .put("askPrice", 101).put("bidPrice", 100).put("instId", symbol));

        gated.tick(s);

        assertFalse(captured.isEmpty());
        assertEquals(30, captured.getFirst().volume().intValueExact());
        verify(gw, never()).eventEntry(any());
        verify(db).recordRejected(eq(s), any(), contains("可用资金"));
        verify(db).update(eq(s.sessionId()), eq("STOPPED"), any(), any(), any(), any(), any(), any());
    }
    @Test void schedulerRegistersWithoutBeanNameConflict() {
        try(var context=new org.springframework.context.annotation.AnnotationConfigApplicationContext(BtcEventScheduler.class)) {
            assertNotNull(context.getBean("btcEventScheduler",org.springframework.scheduling.TaskScheduler.class));
        }
    }
    private QuantLiveRepository.ProtectionState activeProtection() {
        return new QuantLiveRepository.ProtectionState(true,"人工保护",m.createArrayNode(),"preview","digest",
                now,"operator",null,null,false,null,now);
    }
    @Test void windowAndLongSizing() {
        assertTrue(BtcEventExecution.timely(close,close));assertFalse(BtcEventExecution.timely(close,close.plusSeconds(60)));
        assertEquals(0,bd("108.3").compareTo(BtcEventExecution.target(bd("101.1"),bd("97.5"),bd("2"),bd("0.1"),true)));
        assertThrows(IllegalArgumentException.class,()->BtcEventExecution.target(bd("97"),bd("98"),bd("2"),bd(".1"),true));
    }
    private static BigDecimal bd(String value) { return new BigDecimal(value); }
}
