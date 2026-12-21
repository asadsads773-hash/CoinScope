package com.stockvision.quant;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static com.stockvision.quant.QuantLiveModels.Session;

class QuantStrategyIncomeTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private static final String BTC = "BTC-USDT-SWAP";
    private static final Instant NOW = Instant.parse("2026-11-27T12:00:00Z");

    @Test void invalidFillCannotReconcileAsFlatOrClaimAccountIncome() {
        var session = new Session("one", "account", "double-ma", "BTC SMA", BTC, "4H", mapper.createObjectNode(),
                BigDecimal.ONE, BigDecimal.ONE, "RUNNING", "STOPPED", NOW, NOW, null, null, "", mapper.createObjectNode());
        var broker = mapper.createObjectNode();
        broker.putObject("connection").put("connected", true);
        broker.putArray("positions");
        var account = mapper.createObjectNode().put("complete", true).put("netRealizedPnl", BigDecimal.ONE);
        var bill = new QuantStrategyIncome.Bill(BTC, "99", "isolated", true, false, BigDecimal.ONE, BigDecimal.ZERO);
        var order = mapper.createObjectNode().put("orderId", "99").put("direction", "LONG");
        var owned = new QuantLiveRepository.Owned("client", order, NOW);
        var report = QuantStrategyIncome.report(mapper, account, List.of(bill), List.of(session), s -> List.of(owned), broker, NOW);
        var row = report.path("strategies").get(0);
        assertFalse(row.path("reconciled").asBoolean());
        assertTrue(row.path("netRealizedPnl").isNull());
        assertEquals(1, report.path("unattributedNetRealizedPnl").asInt());
    }

    @Test void fundingIsAttributedOnlyWhenThePositionAndBillOwnershipReconcile() {
        var owned = new QuantLiveRepository.Owned("owned-client", mapper.createObjectNode().put("orderId", "99")
                .put("traded", 2).put("direction", "LONG"), NOW);
        var session = new Session("session", "account", "double-ma", "BTC SMA", BTC, "4H", mapper.createObjectNode(),
                BigDecimal.ONE, BigDecimal.ONE, "RUNNING", "STOPPED", NOW, NOW, null, null, "", mapper.createObjectNode());
        var trade = new QuantStrategyIncome.Bill(BTC, "99", "isolated", true, false, new BigDecimal("2.4"), new BigDecimal("-.2"));
        var funding = new QuantStrategyIncome.Bill("funding-1", 0L, BTC, "", "", "isolated", "173",
                false, true, new BigDecimal("-.3"), BigDecimal.ZERO, new BigDecimal("-.3"), null, null);
        var broker = mapper.createObjectNode();
        broker.putObject("connection").put("connected", true);
        broker.putArray("positions").addObject().put("instId", BTC).put("marginMode", "isolated").put("volume", 2);
        var account = mapper.createObjectNode().put("complete", true).put("netRealizedPnl", new BigDecimal("1.9"));
        var report = QuantStrategyIncome.report(mapper, account, List.of(trade, funding), List.of(session), item -> List.of(owned), broker, NOW);
        assertEquals(new BigDecimal("1.9"), report.path("strategies").get(0).path("netRealizedPnl").decimalValue());
        assertEquals(1, report.path("strategies").get(0).path("fundingBillCount").asInt());
        assertEquals("funding-1", report.path("strategies").get(0).path("fundingBillIds").get(0).asText());
        assertEquals(0, report.path("unattributedNetRealizedPnl").decimalValue().signum());

        var other = new Session("short", "account", "double-ma", "BTC short", BTC, "4H", mapper.createObjectNode(),
                BigDecimal.ONE, BigDecimal.ONE, "RUNNING", "STOPPED", NOW, NOW, null, null, "", mapper.createObjectNode());
        var shortOrder = new QuantLiveRepository.Owned("short-client", mapper.createObjectNode().put("orderId", "100")
                .put("traded", 2).put("direction", "SHORT"), NOW);
        var flat = broker.deepCopy();
        flat.putArray("positions");
        var offset = QuantStrategyIncome.report(mapper, account, List.of(trade), List.of(session,other),
                item -> List.of(item == session ? owned : shortOrder), flat, NOW);
        for (var row : offset.path("strategies")) assertTrue(row.path("netRealizedPnl").isNull());
        assertEquals(account.path("netRealizedPnl"), offset.path("unattributedNetRealizedPnl"));
        flat.withObject("connection").put("environment","DEMO").put("posMode","long_short_mode");
        var legs=flat.putArray("positions");
        for(int side : new int[]{1,-1}) legs.addObject().put("instId",BTC).put("marginMode","isolated")
                .put("volume",2*side).put("posSide",side>0?"long":"short");
        var hedged=QuantStrategyIncome.report(mapper,account,List.of(trade),List.of(session,other),
                item -> List.of(item==session ? owned:shortOrder),flat,NOW);
        assertEquals(new BigDecimal("2.2"),hedged.path("strategies").get(0).path("netRealizedPnl").decimalValue());
        flat.putArray("positions");
        var missing=QuantStrategyIncome.report(mapper,account,List.of(trade),List.of(session,other),
                item -> List.of(item==session ? owned:shortOrder),flat,NOW);
        for(var row:missing.path("strategies"))assertTrue(row.path("netRealizedPnl").isNull());

        var manual = new QuantStrategyIncome.Bill(BTC, "external", "isolated", true, false, BigDecimal.ONE, BigDecimal.ZERO);
        account.put("netRealizedPnl", new BigDecimal("2.9"));
        var uncertain = QuantStrategyIncome.report(mapper, account, List.of(trade, funding, manual), List.of(session), item -> List.of(owned), broker, NOW);
        assertTrue(uncertain.path("strategies").get(0).path("netRealizedPnl").isNull());
        assertEquals(new BigDecimal("-.3"), uncertain.path("unattributedFundingPnl").decimalValue());
        assertEquals(new BigDecimal("2.9"), uncertain.path("unattributedNetRealizedPnl").decimalValue());
    }
}
