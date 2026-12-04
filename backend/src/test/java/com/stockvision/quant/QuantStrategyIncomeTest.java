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

    @Test void fundingIsAttributedOnlyWhenThePositionAndBillOwnershipReconcile() {
        var owned = new QuantLiveRepository.Owned("owned-client", mapper.createObjectNode().put("orderId", "99")
                .put("traded", 2).put("direction", "LONG"), NOW);
        var session = new Session("session", "account", "double-ma", "BTC SMA", BTC, "4H", mapper.createObjectNode(),
                BigDecimal.ONE, BigDecimal.ONE, "RUNNING", "STOPPED", NOW, NOW, null, null, "", mapper.createObjectNode());
        var trade = new QuantStrategyIncome.Bill(BTC, "99", "isolated", true, false, new BigDecimal("2.4"), new BigDecimal("-.2"));
        var funding = new QuantStrategyIncome.Bill(BTC, "", "isolated", false, true, new BigDecimal("-.3"), BigDecimal.ZERO);
        var broker = mapper.createObjectNode();
        broker.putObject("connection").put("connected", true);
        broker.putArray("positions").addObject().put("instId", BTC).put("marginMode", "isolated").put("volume", 2);
        var account = mapper.createObjectNode().put("complete", true).put("netRealizedPnl", new BigDecimal("1.9"));
        var report = QuantStrategyIncome.report(mapper, account, List.of(trade, funding), List.of(session), item -> List.of(owned), broker, NOW);
        assertEquals(new BigDecimal("1.9"), report.path("strategies").get(0).path("netRealizedPnl").decimalValue());
        assertEquals(0, report.path("unattributedNetRealizedPnl").decimalValue().signum());

        var manual = new QuantStrategyIncome.Bill(BTC, "external", "isolated", true, false, BigDecimal.ONE, BigDecimal.ZERO);
        account.put("netRealizedPnl", new BigDecimal("2.9"));
        var uncertain = QuantStrategyIncome.report(mapper, account, List.of(trade, funding, manual), List.of(session), item -> List.of(owned), broker, NOW);
        assertTrue(uncertain.path("strategies").get(0).path("netRealizedPnl").isNull());
        assertEquals(new BigDecimal("-.3"), uncertain.path("unattributedFundingPnl").decimalValue());
        assertEquals(new BigDecimal("2.9"), uncertain.path("unattributedNetRealizedPnl").decimalValue());
    }
}
