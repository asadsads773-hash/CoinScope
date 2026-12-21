package com.stockvision.quant;

import static com.stockvision.quant.QuantLiveModels.Session;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class QuantIncomeCostTest {
    private static final String SYMBOL = "BTC-USDT-SWAP";
    final ObjectMapper mapper = new ObjectMapper();
    final OKXDemoGateway gateway = mock(OKXDemoGateway.class);
    final QuantLiveRepository repository = mock(QuantLiveRepository.class);
    final Instant now = Instant.parse("2026-12-18T05:00:00Z");
    final QuantIncomeService service = new QuantIncomeService(gateway,mapper,
            Clock.fixed(now,ZoneOffset.UTC),repository,OkxTradingEnvironment.DEMO);

    ObjectNode bill(String id, String subtype, String pnl, String fee, String price, String size, String order) {
        BigDecimal change = new BigDecimal(pnl).add(new BigDecimal(fee));
        return mapper.createObjectNode().put("billId",id).put("type","2").put("subType",subtype)
                .put("instId",SYMBOL).put("mgnMode","isolated").put("ordId",order)
                .put("pnl",pnl).put("fee",fee).put("balChg",change).put("px",price).put("sz",size)
                .put("ts",now.minusSeconds(53).toEpochMilli()).put("instType","SWAP").put("ccy","USDT");
    }

    ObjectNode fill(String billId, String exchangeTradeId, String order, String client, String direction,
                    String price, String size, String fee, String pnl, Instant at) {
        ObjectNode node = mapper.createObjectNode().put("tradeId",SYMBOL+":"+exchangeTradeId)
                .put("exchangeTradeId",exchangeTradeId).put("orderId",order).put("clientOrderId",client)
                .put("instId",SYMBOL).put("direction",direction).put("price",price).put("volume",size)
                .put("fee",fee).put("feeCcy","USDT").put("realizedPnl",pnl).put("datetime",at.toString());
        if (billId == null || billId.isBlank()) node.putNull("billId");
        else node.put("billId",billId);
        return node;
    }

    ObjectNode intent(String client, String policy, boolean postOnly, String bid, String ask, Instant quoteAt) {
        ObjectNode intent = mapper.createObjectNode().put("clientOrderId",client)
                .put("executionPolicy",policy).put("postOnly",postOnly)
                .put("direction","LONG").put("offset","OPEN");
        intent.putObject("costReference").put("source","ARRIVAL_BOOK").put("bid",new BigDecimal(bid))
                .put("ask",new BigDecimal(ask)).put("quoteAt",quoteAt.toString());
        return intent;
    }

    ObjectNode specification() {
        return mapper.createObjectNode().put("instId",SYMBOL).put("ctVal","0.01");
    }

    Session session() {
        return new Session("session","account","double-ma","BTC SMA",SYMBOL,"4H",
                mapper.createObjectNode(),BigDecimal.ONE,new BigDecimal("0.1"),"RUNNING","STOPPED",
                now.minusSeconds(120),now,now,now,"",mapper.createObjectNode());
    }

    void stubBooks(JsonNode bills, JsonNode fills) {
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(bills);
        when(gateway.transferBills(anyLong(),anyLong(),isNull())).thenReturn(mapper.createArrayNode());
        when(gateway.fillHistory(anyLong(),anyLong(),nullable(String.class))).thenReturn(fills);
    }

    void stubIntent(Session session, String client, String order, JsonNode intent) {
        when(repository.incomeSessions()).thenReturn(List.of(session));
        when(repository.links(session)).thenReturn(List.of(new QuantLiveRepository.Owned(client,
                mapper.createObjectNode().put("orderId",order),now,intent)));
    }

    void assertDecimal(String expected, JsonNode actual) {
        assertEquals(0,new BigDecimal(expected).compareTo(actual.decimalValue()),
                () -> "expected " + expected + " but was " + actual);
    }

    @Test void dividesActualBillCostFromArrivalSpreadAndSlippageWithoutDeductingItAgain() {
        Instant quoteAt = now.minusSeconds(55);
        var bill = bill("101","3","0","-0.04","100.12","2","order-1");
        var fill = fill("101","9001","order-1","client-1","LONG","100.12","2","-0.04","0",quoteAt.plusSeconds(1));
        var session = session();
        stubBooks(mapper.createArrayNode().add(bill),mapper.createArrayNode().add(fill));
        stubIntent(session,"client-1","order-1",intent("client-1","FOK_ENTRY",false,"100","100.1",quoteAt));
        when(gateway.cachedInstrument(SYMBOL)).thenReturn(specification());

        var report = service.costAnalysis();
        assertTrue(report.path("complete").asBoolean());
        assertEquals("TRADE_COST_7D",report.path("scope").asText());
        assertEquals("BILL_ACTUAL_PLUS_ANALYSIS_ONLY_ESTIMATE",report.path("costTreatment").asText());
        assertEquals(1,report.path("fillCount").asInt());
        assertEquals(1,report.path("estimatedCount").asInt());
        assertTrue(report.path("fillSetDigest").asText().matches("sha256:[0-9a-f]{64}"));
        var item = report.path("items").get(0);
        assertEquals("BUY",item.path("side").asText());
        assertEquals("OPEN",item.path("positionEffect").asText());
        assertDecimal("-0.04",item.at("/actual/feeSigned"));
        assertDecimal("-0.04",item.at("/actual/netAfterFee"));
        assertDecimal("2.0024",item.at("/execution/notionalUsdt"));
        assertEquals("ARRIVAL_BOOK",item.at("/reference/source").asText());
        assertTrue(item.at("/reference/usedForExecutionEstimate").asBoolean());
        assertDecimal("100.1",item.at("/reference/nearTouch"));
        assertDecimal("9.995002498751",item.at("/reference/quotedSpreadBps"));
        assertDecimal("4.997501249375",item.at("/estimated/halfSpreadBps"));
        assertDecimal("1.99900049975",item.at("/estimated/slippageBps"));
        assertDecimal("6.996501749125",item.at("/estimated/totalDeviationBps"));
        assertDecimal("0.001",item.at("/estimated/halfSpreadUsdt"));
        assertDecimal("0.0004",item.at("/estimated/slippageUsdt"));
        assertDecimal("0.0014",item.at("/estimated/totalDeviationUsdt"));
        assertFalse(item.at("/estimated/includedInActualNet").asBoolean());
        assertTrue(item.at("/reconciliation/reconciled").asBoolean());
        verify(gateway,never()).ticker(anyString());
    }

    @Test void contractMultiplierFromVerifiedInstrumentIsAppliedOnce() {
        Instant quoteAt = now.minusSeconds(55);
        var bill = bill("107","3","0","-0.04","100.12","2","order-7");
        var fill = fill("107","9007","order-7","client-7","LONG","100.12","2","-0.04","0",quoteAt.plusSeconds(1));
        var session = session();
        stubBooks(mapper.createArrayNode().add(bill),mapper.createArrayNode().add(fill));
        stubIntent(session,"client-7","order-7",intent("client-7","FOK_ENTRY",false,"100","100.1",quoteAt));
        when(gateway.cachedInstrument(SYMBOL)).thenReturn(specification().put("ctMult","2"));

        var item = service.costAnalysis().path("items").get(0);
        assertDecimal("0.02",item.at("/execution/contractValue"));
        assertDecimal("0.04",item.at("/execution/baseQuantity"));
        assertDecimal("4.0048",item.at("/execution/notionalUsdt"));
        assertDecimal("0.002",item.at("/estimated/halfSpreadUsdt"));
        assertDecimal("0.0008",item.at("/estimated/slippageUsdt"));
        assertDecimal("0.0028",item.at("/estimated/totalDeviationUsdt"));
    }

    @Test void passiveMakerOrderKeepsRebateAndDoesNotPretendPlacementQuoteIsFillCost() {
        Instant quoteAt = now.minusSeconds(54);
        var bill = bill("102","5","10","0.02","100.02","2","order-2");
        var fill = fill("102","9002","order-2","client-2","SHORT","100.02","2","0.02","10",quoteAt.plusSeconds(1));
        var session = session();
        stubBooks(mapper.createArrayNode().add(bill),mapper.createArrayNode().add(fill));
        stubIntent(session,"client-2","order-2",intent("client-2","",true,"100","100.1",quoteAt)
                .put("direction","SHORT").put("offset","CLOSE"));
        when(gateway.cachedInstrument(SYMBOL)).thenReturn(specification());

        var item = service.costAnalysis().path("items").get(0);
        assertDecimal("0.02",item.at("/actual/feeSigned"));
        assertDecimal("10.02",item.at("/actual/netAfterFee"));
        assertFalse(item.at("/reference/usedForExecutionEstimate").asBoolean());
        assertEquals("PASSIVE_ORDER_PLACEMENT_ONLY",item.path("estimateUnavailableReason").asText());
        assertEquals("PASSIVE_ORDER_PLACEMENT_ONLY",item.at("/reference/reason").asText());
        assertTrue(item.path("estimated").isNull());
    }

    @Test void priceImprovementRemainsNegativeAnalysisCost() {
        Instant quoteAt = now.minusSeconds(54);
        var bill = bill("103","3","0","-0.04","100.04","2","order-3");
        var fill = fill("103","9003","order-3","client-3","LONG","100.04","2","-0.04","0",quoteAt.plusSeconds(1));
        var session = session();
        stubBooks(mapper.createArrayNode().add(bill),mapper.createArrayNode().add(fill));
        stubIntent(session,"client-3","order-3",intent("client-3","FOK_ENTRY",false,"100","100.1",quoteAt));
        when(gateway.cachedInstrument(SYMBOL)).thenReturn(specification());

        var item = service.costAnalysis().path("items").get(0);
        assertDecimal("0.001",item.at("/estimated/halfSpreadUsdt"));
        assertDecimal("-0.0012",item.at("/estimated/slippageUsdt"));
        assertDecimal("-0.0002",item.at("/estimated/totalDeviationUsdt"));
        assertDecimal("-0.04",item.at("/actual/netAfterFee"));
    }

    @Test void missingPlacementQuoteLeavesActualsVisibleWithoutUsingCurrentTicker() {
        Instant at = now.minusSeconds(54);
        var bill = bill("104","3","0","-0.04","100.1","2","order-4");
        var fill = fill("104","9004","order-4","client-4","LONG","100.1","2","-0.04","0",at);
        var session = session();
        stubBooks(mapper.createArrayNode().add(bill),mapper.createArrayNode().add(fill));
        stubIntent(session,"client-4","order-4",mapper.createObjectNode().put("clientOrderId","client-4")
                .put("executionPolicy","FOK_ENTRY").put("direction","LONG").put("offset","OPEN"));
        when(gateway.cachedInstrument(SYMBOL)).thenReturn(specification());

        var item = service.costAnalysis().path("items").get(0);
        assertDecimal("-0.04",item.at("/actual/netAfterFee"));
        assertEquals("QUOTE_NOT_RECORDED",item.path("estimateUnavailableReason").asText());
        assertTrue(item.path("reference").isNull());
        assertTrue(item.path("estimated").isNull());
        verify(gateway,never()).ticker(anyString());
    }

    @Test void fillAndBillAmountConflictBlocksEstimateButKeepsAuthoritativeBillFee() {
        Instant quoteAt = now.minusSeconds(54);
        var bill = bill("105","3","0","-0.04","100.1","2","order-5");
        var fill = fill("105","9005","order-5","client-5","LONG","100.1","2","-0.05","0",quoteAt.plusSeconds(1));
        var session = session();
        stubBooks(mapper.createArrayNode().add(bill),mapper.createArrayNode().add(fill));
        stubIntent(session,"client-5","order-5",intent("client-5","FOK_ENTRY",false,"100","100.1",quoteAt));
        when(gateway.cachedInstrument(SYMBOL)).thenReturn(specification());

        var item = service.costAnalysis().path("items").get(0);
        assertDecimal("-0.04",item.at("/actual/feeSigned"));
        assertFalse(item.at("/reconciliation/feeMatched").asBoolean());
        assertFalse(item.at("/reconciliation/reconciled").asBoolean());
        assertEquals("FILL_BILL_MISMATCH",item.path("estimateUnavailableReason").asText());
        assertTrue(item.path("estimated").isNull());
    }

    @Test void missingContractValueBlocksNotionalButDoesNotInventZero() {
        Instant quoteAt = now.minusSeconds(54);
        var bill = bill("106","3","0","-0.04","100.1","2","order-6");
        var fill = fill("106","9006","order-6","client-6","LONG","100.1","2","-0.04","0",quoteAt.plusSeconds(1));
        var session = session();
        stubBooks(mapper.createArrayNode().add(bill),mapper.createArrayNode().add(fill));
        stubIntent(session,"client-6","order-6",intent("client-6","FOK_ENTRY",false,"100","100.1",quoteAt));
        when(gateway.cachedInstrument(SYMBOL)).thenReturn(null);
        when(gateway.instrument(SYMBOL)).thenReturn(null);

        var item = service.costAnalysis().path("items").get(0);
        assertDecimal("-0.04",item.at("/actual/netAfterFee"));
        assertTrue(item.path("execution").isNull());
        assertTrue(item.path("estimated").isNull());
        assertEquals("CONTRACT_SPEC_UNAVAILABLE",item.path("estimateUnavailableReason").asText());
    }

    @Test void fillHistoryPaginatesByBillIdBeforeMatchingTheSelectedTradeBill() {
        Instant at = now.minusSeconds(54);
        var bills = mapper.createArrayNode().add(bill("101","3","0","-0.04","100.1","2","order-101"));
        var first = mapper.createArrayNode();
        for (int index = 1; index <= 100; index++)
            first.add(fill("" + index,"" + (9000+index),"order-" + index,"client-" + index,
                    "LONG","100.1","2","-0.04","0",at));
        var second = mapper.createArrayNode().add(fill("101","9101","order-101","client-101",
                "LONG","100.1","2","-0.04","0",at));
        second.add(second.get(0));
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(bills);
        when(gateway.transferBills(anyLong(),anyLong(),isNull())).thenReturn(mapper.createArrayNode());
        when(gateway.fillHistory(anyLong(),anyLong(),isNull())).thenReturn(first);
        when(gateway.fillHistory(anyLong(),anyLong(),eq("100"))).thenReturn(second);

        var report = service.costAnalysis();
        assertTrue(report.path("complete").asBoolean());
        assertTrue(report.path("fillScanComplete").asBoolean());
        assertEquals(101,report.path("fillCount").asInt());
        assertEquals(1,report.path("fillDuplicateIgnoredCount").asInt());
        assertEquals(1,report.path("matchedFillCount").asInt());
        assertEquals(1,report.path("items").size());
        assertEquals("9101",report.at("/items/0/exchangeTradeId").asText());
        assertEquals(SYMBOL + ":9101",report.at("/items/0/fillId").asText());
        verify(gateway).fillHistory(anyLong(),anyLong(),eq("100"));
    }

    @Test void multiplePartialFillsStayMatchedByTheirOwnBillIds() {
        Instant at = now.minusSeconds(54);
        var bills = mapper.createArrayNode()
                .add(bill("201","3","0","-0.02","100.1","1","order-shared")
                        .put("ts",now.minusSeconds(60).toEpochMilli()))
                .add(bill("202","3","0","-0.03","100.2","1","order-shared")
                        .put("ts",now.minusSeconds(61).toEpochMilli()));
        var fills = mapper.createArrayNode()
                .add(fill("201","9201","order-shared","client-shared","LONG","100.1","1","-0.02","0",at))
                .add(fill("202","9202","order-shared","client-shared","LONG","100.2","1","-0.03","0",at));
        stubBooks(bills,fills);

        var report = service.costAnalysis();
        assertTrue(report.path("complete").asBoolean());
        assertEquals(2,report.path("matchedFillCount").asInt());
        assertEquals("201",report.at("/items/0/billId").asText());
        assertEquals("202",report.at("/items/1/billId").asText());
        assertEquals("9201",report.at("/items/0/exchangeTradeId").asText());
        assertEquals("9202",report.at("/items/1/exchangeTradeId").asText());
        assertTrue(report.at("/items/0/reconciliation/fillMatched").asBoolean());
        assertTrue(report.at("/items/1/reconciliation/fillMatched").asBoolean());
    }

    @Test void oneUnidentifiedFillDoesNotMatchTwoIdenticalBillsOrDoubleEstimate() {
        Instant quoteAt = now.minusSeconds(54);
        var first = bill("401","3","0","-0.02","100.1","1","order-shared");
        var second = bill("402","3","0","-0.02","100.1","1","order-shared")
                .put("ts",now.minusSeconds(60).toEpochMilli());
        var fill = fill("","9401","order-shared","client-shared","LONG","100.1","1","-0.02","0",quoteAt.plusSeconds(1));
        var session = session();
        stubBooks(mapper.createArrayNode().add(first).add(second),mapper.createArrayNode().add(fill));
        stubIntent(session,"client-shared","order-shared",
                intent("client-shared","FOK_ENTRY",false,"100","100.1",quoteAt));
        when(gateway.cachedInstrument(SYMBOL)).thenReturn(specification());

        var report = service.costAnalysis();
        assertEquals(2,report.path("itemCount").asInt());
        assertEquals(1,report.path("fillCount").asInt());
        assertEquals(1,report.path("matchedFillCount").asInt());
        assertEquals(1,report.path("estimatedCount").asInt());
        assertEquals("9401",report.at("/items/0/exchangeTradeId").asText());
        assertEquals("401",report.at("/items/0/billId").asText());
        assertEquals("FILL_ALREADY_ALLOCATED",report.at("/items/1/estimateUnavailableReason").asText());
        assertFalse(report.at("/items/1/reconciliation/fillMatched").asBoolean());
        assertFalse(report.at("/items/1/reconciliation/reconciled").asBoolean());
        assertTrue(report.at("/items/1/estimated").isNull());
        assertDecimal("-0.02",report.at("/items/1/actual/feeSigned"));
    }

    @Test void exactBillIdAssignmentWinsOverSingleOrderFallbackCandidate() {
        Instant quoteAt = now.minusSeconds(54);
        var fallbackBill = bill("411","3","0","-0.03","100.2","1","order-fallback");
        var exactBill = bill("412","3","0","-0.02","100.1","1","order-fallback")
                .put("ts",now.minusSeconds(60).toEpochMilli());
        var fallbackFill = fill("","9411","order-fallback","client-fallback","LONG","100.2","1","-0.03","0",quoteAt.plusSeconds(1));
        var exactFill = fill("412","9412","order-fallback","client-fallback","LONG","100.1","1","-0.02","0",quoteAt.plusSeconds(1));
        var session = session();
        stubBooks(mapper.createArrayNode().add(fallbackBill).add(exactBill),
                mapper.createArrayNode().add(fallbackFill).add(exactFill));
        stubIntent(session,"client-fallback","order-fallback",
                intent("client-fallback","FOK_ENTRY",false,"100","100.1",quoteAt));
        when(gateway.cachedInstrument(SYMBOL)).thenReturn(specification());

        var report = service.costAnalysis();
        assertEquals(2,report.path("matchedFillCount").asInt());
        assertEquals("9411",report.at("/items/0/exchangeTradeId").asText());
        assertEquals("9412",report.at("/items/1/exchangeTradeId").asText());
        assertTrue(report.at("/items/0/reconciliation/reconciled").asBoolean());
        assertTrue(report.at("/items/1/reconciliation/reconciled").asBoolean());
    }

    @Test void legitimateOneToOneOrderFallbackStillMatches() {
        Instant quoteAt = now.minusSeconds(54);
        var bill = bill("413","3","0","-0.04","100.1","2","order-partial");
        var fill = fill("","9413","order-partial","client-partial","LONG","100.1","2","-0.04","0",quoteAt.plusSeconds(1));
        var session = session();
        stubBooks(mapper.createArrayNode().add(bill),mapper.createArrayNode().add(fill));
        stubIntent(session,"client-partial","order-partial",
                intent("client-partial","FOK_ENTRY",false,"100","100.1",quoteAt));
        when(gateway.cachedInstrument(SYMBOL)).thenReturn(specification());

        var report = service.costAnalysis();
        assertEquals(1,report.path("matchedFillCount").asInt());
        assertEquals(1,report.path("estimatedCount").asInt());
        assertEquals("9413",report.at("/items/0/exchangeTradeId").asText());
        assertTrue(report.at("/items/0/reconciliation/reconciled").asBoolean());
    }

    @Test void billEventAndIntentBuyWithSellFillBlocksReconciliationAndEstimate() {
        Instant quoteAt = now.minusSeconds(54);
        var bill = bill("414","3","0","-0.04","100.1","2","order-conflict");
        var fill = fill("414","9414","order-conflict","client-conflict","SHORT","100.1","2","-0.04","0",quoteAt.plusSeconds(1));
        var session = session();
        stubBooks(mapper.createArrayNode().add(bill),mapper.createArrayNode().add(fill));
        stubIntent(session,"client-conflict","order-conflict",
                intent("client-conflict","FOK_ENTRY",false,"100","100.1",quoteAt));
        when(gateway.cachedInstrument(SYMBOL)).thenReturn(specification());

        var item = service.costAnalysis().path("items").get(0);
        assertEquals("BUY",item.path("side").asText());
        assertEquals("SHORT",fill.path("direction").asText());
        assertEquals("OPEN",item.path("positionEffect").asText());
        assertFalse(item.at("/reconciliation/reconciled").asBoolean());
        assertTrue(item.path("estimated").isNull());
        assertEquals("SIDE_CONFLICT",item.path("estimateUnavailableReason").asText());
    }

    @Test void unknownFillDirectionCodeFailsClosed() {
        Instant quoteAt = now.minusSeconds(54);
        var bill = bill("415","3","0","-0.04","100.1","2","order-unknown");
        var fill = fill("415","9415","order-unknown","client-unknown","BUY","100.1","2","-0.04","0",quoteAt.plusSeconds(1));
        var session = session();
        stubBooks(mapper.createArrayNode().add(bill),mapper.createArrayNode().add(fill));
        stubIntent(session,"client-unknown","order-unknown",
                intent("client-unknown","FOK_ENTRY",false,"100","100.1",quoteAt));
        when(gateway.cachedInstrument(SYMBOL)).thenReturn(specification());

        var item = service.costAnalysis().path("items").get(0);
        assertEquals("BUY",item.path("side").asText());
        assertFalse(item.at("/reconciliation/reconciled").asBoolean());
        assertTrue(item.path("estimated").isNull());
        assertEquals("SIDE_UNKNOWN",item.path("estimateUnavailableReason").asText());
    }

    @Test void positionEffectConflictWithIntentFailsClosed() {
        Instant quoteAt = now.minusSeconds(54);
        var bill = bill("416","5","10","0.02","100.02","2","order-effect");
        var fill = fill("416","9416","order-effect","client-effect","SHORT","100.02","2","0.02","10",quoteAt.plusSeconds(1));
        var session = session();
        var intent = intent("client-effect","IOC_EXIT",false,"100","100.1",quoteAt)
                .put("direction","SHORT").put("offset","OPEN");
        stubBooks(mapper.createArrayNode().add(bill),mapper.createArrayNode().add(fill));
        stubIntent(session,"client-effect","order-effect",intent);
        when(gateway.cachedInstrument(SYMBOL)).thenReturn(specification());

        var item = service.costAnalysis().path("items").get(0);
        assertEquals("CLOSE",item.path("positionEffect").asText());
        assertFalse(item.at("/reconciliation/reconciled").asBoolean());
        assertTrue(item.path("estimated").isNull());
        assertEquals("POSITION_EFFECT_CONFLICT",item.path("estimateUnavailableReason").asText());
    }

    @Test void mismatchedClientOrderIdBlocksIntentAndEstimate() {
        Instant quoteAt = now.minusSeconds(54);
        var bill = bill("417","3","0","-0.04","100.1","2","order-client");
        var fill = fill("417","9417","order-client","client-other","LONG","100.1","2","-0.04","0",quoteAt.plusSeconds(1));
        var session = session();
        stubBooks(mapper.createArrayNode().add(bill),mapper.createArrayNode().add(fill));
        stubIntent(session,"client-expected","order-client",
                intent("client-expected","FOK_ENTRY",false,"100","100.1",quoteAt));
        when(gateway.cachedInstrument(SYMBOL)).thenReturn(specification());

        var item = service.costAnalysis().path("items").get(0);
        assertTrue(item.path("estimated").isNull());
        assertEquals("ORDER_INTENT_NOT_FOUND",item.path("estimateUnavailableReason").asText());
    }

    @Test void conflictingOrderIntentIndexFailsClosed() {
        Instant quoteAt = now.minusSeconds(54);
        var bill = bill("418","3","0","-0.04","100.1","2","order-ambiguous");
        var fill = fill("418","9418","order-ambiguous","client-ambiguous","LONG","100.1","2","-0.04","0",quoteAt.plusSeconds(1));
        var session = session();
        stubBooks(mapper.createArrayNode().add(bill),mapper.createArrayNode().add(fill));
        when(repository.incomeSessions()).thenReturn(List.of(session));
        when(repository.links(session)).thenReturn(List.of(
                new QuantLiveRepository.Owned("client-a",
                        mapper.createObjectNode().put("orderId","order-ambiguous"),now,
                        intent("client-a","FOK_ENTRY",false,"100","100.1",quoteAt)),
                new QuantLiveRepository.Owned("client-b",
                        mapper.createObjectNode().put("orderId","order-ambiguous"),now,
                        intent("client-b","IOC_EXIT",false,"101","100.2",quoteAt))));
        when(gateway.cachedInstrument(SYMBOL)).thenReturn(specification());

        var item = service.costAnalysis().path("items").get(0);
        assertTrue(item.path("estimated").isNull());
        assertEquals("ORDER_INTENT_NOT_FOUND",item.path("estimateUnavailableReason").asText());
    }

    @Test void outOfOrderFillsStillMatchEachBillByExactBillId() {
        Instant at = now.minusSeconds(54);
        var first = bill("421","3","0","-0.02","100.1","1","order-out").put("ts",now.minusSeconds(60).toEpochMilli());
        var second = bill("422","3","0","-0.02","100.2","1","order-out").put("ts",now.minusSeconds(52).toEpochMilli());
        var lateFill = fill("421","9421","order-out","client-out","LONG","100.1","1","-0.02","0",at);
        var earlyFill = fill("422","9422","order-out","client-out","LONG","100.2","1","-0.02","0",at);
        var session = session();
        stubBooks(mapper.createArrayNode().add(first).add(second),
                mapper.createArrayNode().add(earlyFill).add(lateFill));
        stubIntent(session,"client-out","order-out",
                intent("client-out","FOK_ENTRY",false,"100","100.1",at.minusSeconds(1)));
        when(gateway.cachedInstrument(SYMBOL)).thenReturn(specification());

        var report = service.costAnalysis();
        assertEquals(2,report.path("matchedFillCount").asInt());
        assertEquals("422",report.at("/items/0/billId").asText());
        assertEquals("9422",report.at("/items/0/exchangeTradeId").asText());
        assertEquals("421",report.at("/items/1/billId").asText());
        assertEquals("9421",report.at("/items/1/exchangeTradeId").asText());
        assertTrue(report.at("/items/0/reconciliation/reconciled").asBoolean());
        assertTrue(report.at("/items/1/reconciliation/reconciled").asBoolean());
    }

    @Test void iocExitSellSampleEstimatesWithoutDeductingActualCostTwice() {
        Instant quoteAt = now.minusSeconds(54);
        var bill = bill("423","5","12","-0.05","99.9","2","order-ioc");
        var fill = fill("423","9423","order-ioc","client-ioc","SHORT","99.9","2","-0.05","12",quoteAt.plusSeconds(1));
        var session = session();
        stubBooks(mapper.createArrayNode().add(bill),mapper.createArrayNode().add(fill));
        stubIntent(session,"client-ioc","order-ioc",intent("client-ioc","IOC_EXIT",false,"99.8","100",quoteAt)
                .put("direction","SHORT").put("offset","CLOSE"));
        when(gateway.cachedInstrument(SYMBOL)).thenReturn(specification());

        var report = service.costAnalysis();
        var item = report.path("items").get(0);
        assertEquals(1,report.path("matchedFillCount").asInt());
        assertEquals(1,report.path("estimatedCount").asInt());
        assertEquals("SELL",item.path("side").asText());
        assertEquals("CLOSE",item.path("positionEffect").asText());
        assertTrue(item.at("/reconciliation/reconciled").asBoolean());
        assertDecimal("11.95",item.at("/actual/netAfterFee"));
        assertFalse(item.at("/estimated/includedInActualNet").asBoolean());
        assertDecimal("-0.002",item.at("/estimated/slippageUsdt"));
        assertDecimal("0",item.at("/estimated/totalDeviationUsdt"));
        assertEquals("ARRIVAL_BOOK",item.at("/reference/source").asText());
    }

    @Test void accountFillScopeStillMatchesRemovedAssetSymbolsWhenTheyAppearInBills() {
        var bill = bill("301","3","0","-0.04","100.1","2","order-301").put("instId","SOL-USDT-SWAP");
        var fill = fill("301","9301","order-301","client-301","LONG","100.1","2","-0.04","0",now.minusSeconds(54))
                .put("instId","SOL-USDT-SWAP").put("tradeId","SOL-USDT-SWAP:9301");
        stubBooks(mapper.createArrayNode().add(bill),mapper.createArrayNode().add(fill));

        var report = service.costAnalysis();
        assertTrue(report.path("complete").asBoolean());
        assertEquals(1,report.path("fillCount").asInt());
        assertEquals(1,report.path("matchedFillCount").asInt());
        assertEquals("SOL-USDT-SWAP",report.at("/items/0/instId").asText());
    }

    @Test void fillWindowFollowsExchangeTsRatherThanLaterFillTime() {
        Instant boundary = now.minus(java.time.Duration.ofDays(7));
        var bill = bill("302","3","0","-0.04","100.1","2","order-302");
        var fill = fill("302","9302","order-302","client-302","LONG","100.1","2","-0.04","0",boundary.minusSeconds(1))
                .put("exchangeTs",boundary.plusSeconds(1).toString());
        stubBooks(mapper.createArrayNode().add(bill),mapper.createArrayNode().add(fill));

        var report = service.costAnalysis();
        assertTrue(report.path("complete").asBoolean());
        assertEquals(1,report.path("fillCount").asInt());
        assertEquals(1,report.path("matchedFillCount").asInt());
    }

    @Test void incompleteFillHistoryHidesTradeCostAmounts() {
        var bills = mapper.createArrayNode().add(bill("1","3","0","-0.04","100.1","2","order-1"));
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(bills);
        when(gateway.transferBills(anyLong(),anyLong(),isNull())).thenReturn(mapper.createArrayNode());
        when(gateway.fillHistory(anyLong(),anyLong(),nullable(String.class))).thenAnswer(call -> {
            String cursor = call.getArgument(2);
            int offset = cursor == null ? 0 : Integer.parseInt(cursor);
            var rows = mapper.createArrayNode();
            for (int index = 1; index <= 100; index++)
                rows.add(fill("" + (offset+index),"" + (20000+offset+index),"order", "client",
                        "LONG","100.1","2","-0.04","0",now.minusSeconds(54)));
            return rows;
        });

        var report = service.costAnalysis();
        assertFalse(report.path("complete").asBoolean());
        assertFalse(report.path("fillScanComplete").asBoolean());
        assertTrue(report.path("fillSetDigest").isNull());
        assertEquals(0,report.path("items").size());
        assertEquals(5000,report.path("fillCount").asInt());
        verify(gateway,times(50)).fillHistory(anyLong(),anyLong(),any());
    }
}
