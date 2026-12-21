package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class OkxQuantEquitySnapshotSourceTest {
    private static final Instant FROM = Instant.parse("2026-12-18T00:00:00Z");
    private static final Instant TO = FROM.plus(Duration.ofMinutes(10));

    private final ObjectMapper mapper = new ObjectMapper();
    private final OKXDemoGateway gateway = mock(OKXDemoGateway.class);
    private final QuantEquitySnapshotProperties properties = new QuantEquitySnapshotProperties();
    private final OkxQuantEquitySnapshotSource source =
            new OkxQuantEquitySnapshotSource(gateway, mapper, properties);

    @Test
    void observationUsesOnlyTheExchangeSnapshotValues() {
        when(gateway.environment()).thenReturn(OkxTradingEnvironment.DEMO);
        when(gateway.stableAccountId()).thenReturn("99887766");
        when(gateway.equitySnapshot()).thenReturn(mapper.createObjectNode()
                .put("connected", true).put("accountId", "99887766")
                .put("equityUsdt", new BigDecimal("100.25")).put("valuationComplete", true)
                .put("marginUsedUsdt", new BigDecimal("12.5")).put("marginComplete", true));

        var observation = source.observe();
        assertTrue(observation.connected());
        assertEquals("99887766", observation.accountId());
        assertEquals(new BigDecimal("100.25"), observation.equityUsdt());
        assertEquals(new BigDecimal("12.5"), observation.marginUsedUsdt());
        assertTrue(observation.valuationComplete());
        assertTrue(observation.marginComplete());
    }

    @Test
    void transferFlowIsDeduplicatedAndUsesAnOpenLeftClosedRightWindow() {
        ArrayNode page = mapper.createArrayNode()
                .add(bill("1001", FROM.toEpochMilli(), "11", "999"))
                .add(bill("1002", FROM.toEpochMilli() + 1, "11", "500"))
                .add(bill("1002", FROM.toEpochMilli() + 1, "11", "500"))
                .add(bill("1003", TO.toEpochMilli(), "12", "-200"));
        when(gateway.transferBills(FROM.toEpochMilli(), TO.toEpochMilli(), null)).thenReturn(page);

        var flow = source.transferFlow(FROM, TO);
        assertTrue(flow.complete());
        assertEquals(2, flow.billCount());
        assertEquals(0, new BigDecimal("500").compareTo(flow.externalFlowInUsdt()));
        assertEquals(0, new BigDecimal("-200").compareTo(flow.externalFlowOutUsdt()));
        assertEquals(0, new BigDecimal("300").compareTo(flow.externalFlowNetUsdt()));
        assertTrue(flow.digest().matches("[0-9a-f]{64}"));
    }

    @Test
    void conflictingDuplicateAndUnknownTransferKindsFailClosed() {
        when(gateway.transferBills(eq(FROM.toEpochMilli()), eq(TO.toEpochMilli()), isNull()))
                .thenReturn(mapper.createArrayNode()
                        .add(bill("1001", FROM.toEpochMilli() + 1, "11", "500"))
                        .add(bill("1001", FROM.toEpochMilli() + 1, "11", "501")));
        var conflict = source.transferFlow(FROM, TO);
        assertFalse(conflict.complete());
        assertEquals("FLOW_CONFLICT", conflict.reasonCode());
        assertNull(conflict.externalFlowNetUsdt());

        reset(gateway);
        when(gateway.transferBills(eq(FROM.toEpochMilli()), eq(TO.toEpochMilli()), isNull()))
                .thenReturn(mapper.createArrayNode()
                        .add(bill("1002", FROM.toEpochMilli() + 1, "13", "500")));
        var unknown = source.transferFlow(FROM, TO);
        assertFalse(unknown.complete());
        assertEquals("FLOW_CLASSIFICATION_FAILED", unknown.reasonCode());
        assertNull(unknown.externalFlowNetUsdt());
    }

    @Test
    void incompletePaginationAndOverlongWindowsDoNotProduceFlowAmounts() {
        properties.setMaxFlowPages(1);
        ArrayNode fullPage = mapper.createArrayNode();
        for (int index = 0; index < 100; index++) {
            fullPage.add(bill(String.valueOf(2000 + index), FROM.toEpochMilli() + index + 1, "11", "1"));
        }
        when(gateway.transferBills(eq(FROM.toEpochMilli()), eq(TO.toEpochMilli()), isNull())).thenReturn(fullPage);
        var incomplete = source.transferFlow(FROM, TO);
        assertFalse(incomplete.complete());
        assertEquals("FLOW_SCAN_INCOMPLETE", incomplete.reasonCode());
        assertNull(incomplete.externalFlowNetUsdt());
        assertNull(incomplete.digest());

        reset(gateway);
        var tooLong = source.transferFlow(FROM.minus(Duration.ofDays(8)), FROM);
        assertFalse(tooLong.complete());
        assertEquals("FLOW_WINDOW_TOO_LONG", tooLong.reasonCode());
        verifyNoInteractions(gateway);
    }

    private ObjectNode bill(String id, long ts, String subType, String amount) {
        return mapper.createObjectNode().put("billId", id).put("ts", Long.toString(ts))
                .put("type", "1").put("subType", subType).put("ccy", "USDT").put("balChg", amount);
    }
}
