package com.stockvision.quant;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class QuantIncomeServiceTest {
    final ObjectMapper mapper=new ObjectMapper();
    final OKXDemoGateway gateway=mock(OKXDemoGateway.class);
    final Instant now=Instant.parse("2026-11-04T06:00:00Z");
    final QuantIncomeService service=new QuantIncomeService(gateway,mapper,Clock.fixed(now,ZoneOffset.UTC));
    ObjectNode bill(String id,String type,String subtype,String pnl,String fee) {
        ObjectNode row = mapper.createObjectNode().put("billId",id).put("type",type).put("subType",subtype)
                .put("pnl",pnl).put("fee",fee).put("ts",now.minusSeconds(60).toEpochMilli())
                .put("instType","SWAP").put("ccy","USDT");
        try { row.put("balChg",new java.math.BigDecimal(pnl).add(new java.math.BigDecimal(fee))); }
        catch (RuntimeException ignored) { row.put("balChg","0"); }
        return row;
    }
    ObjectNode transfer(String id,String subtype,String amount) {
        return mapper.createObjectNode().put("billId",id).put("type","1").put("subType",subtype)
                .put("balChg",amount).put("pnl","0").put("fee","0")
                .put("ts",now.minusSeconds(60).toEpochMilli()).put("ccy","USDT");
    }
    @BeforeEach void emptyTransfersByDefault() {
        when(gateway.transferBills(anyLong(),anyLong(),nullable(String.class))).thenReturn(mapper.createArrayNode());
    }
    @Test void actualNetIncludesPaidAndReceivedFundingFeesAndRebatesExactlyOnce() {
        var rows=mapper.createArrayNode().add(bill("1","2","3","100","-2"))
            .add(bill("2","8","173","-3","0")).add(bill("3","8","174","1","0"))
            .add(bill("4","2","6","-10","0.5"));
        rows.add(rows.get(0));when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(rows);
        var result=service.income();assertTrue(result.path("complete").asBoolean());
        assertEquals(86.5,result.path("netRealizedPnl").asDouble());assertEquals(-2,result.path("fundingPnl").asDouble());
        assertEquals(-1.5,result.path("tradingFees").asDouble());assertEquals(4,result.path("billCount").asInt());
        service.income();verify(gateway,times(1)).incomeBills(anyLong(),anyLong(),isNull());
    }
    @Test void calendarUsesBeijingMidnightAndReconcilesEachMarketOnlyOnce() {
        long midnight = Instant.parse("2026-11-03T16:00:00Z").toEpochMilli();
        var rows = mapper.createArrayNode()
                .add(bill("1","2","3","10","-0.1").put("ts",midnight-1).put("instId","BTC-USDT-SWAP"))
                .add(bill("2","8","173","-1","0").put("ts",midnight).put("instId","SPY-USDT-SWAP"))
                .add(bill("3","1","11","1000","0"));
        rows.add(rows.get(0));
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(rows);
        var report = service.income();
        var days = report.path("calendar");
        assertEquals(8, days.size());
        assertTrue(days.get(0).path("partial").asBoolean());
        assertEquals(0,days.get(4).path("markets").size());
        assertEquals("2026-11-03",days.get(6).path("date").asText());
        assertEquals(9.9,days.get(6).path("netRealizedPnl").asDouble());
        assertEquals("SPY-USDT-SWAP",days.at("/7/markets/0/instId").asText());
        assertEquals(-1,days.at("/7/markets/0/fundingPnl").asInt());
        assertEquals(8.9,report.path("netRealizedPnl").asDouble());
    }
    @Test void overviewExcludesClosedOrdersAndRejectsEnvironmentMismatch() {
        var snapshot = mapper.createObjectNode();
        var connection = snapshot.putObject("connection").put("connected",true).put("environment","DEMO");
        snapshot.putArray("positions");
        var orders = snapshot.putArray("orders");
        for (String status : java.util.List.of("ALLTRADED","PARTTRADED","NOTTRADED","CANCELLED"))
            orders.addObject().put("status",status);
        when(gateway.state()).thenReturn(snapshot);
        assertEquals(2,service.overview().path("pending").size());
        connection.put("environment","REAL");
        assertThrows(ResponseStatusException.class,service::overview);
    }
    @Test void overviewKeepsContradictoryOrdersAsNeedsReconciliationAndReportsTruncation() {
        var snapshot = mapper.createObjectNode()
                .put("snapshotLimit",100)
                .put("possiblyTruncated",true)
                .put("pendingLimitReached",true)
                .put("historyLimitReached",false)
                .put("snapshotNote","最近订单快照不完整；待核对委托不得视为空委托。");
        snapshot.putObject("connection").put("connected",true).put("environment","DEMO");
        snapshot.putArray("positions");
        var orders = snapshot.putArray("orders");
        for (String status : java.util.List.of("NOTTRADED","PARTTRADED","ALLTRADED","CANCELLED","NEEDS_RECONCILIATION"))
            orders.addObject().put("status",status);
        when(gateway.state()).thenReturn(snapshot);
        var result = service.overview();
        assertEquals(3,result.path("pending").size());
        assertEquals("NEEDS_RECONCILIATION",result.at("/pending/2/status").asText());
        assertEquals(1,result.path("needsReconciliationCount").asInt());
        assertTrue(result.path("possiblyTruncated").asBoolean());
        assertTrue(result.path("pendingLimitReached").asBoolean());
        assertFalse(result.path("historyLimitReached").asBoolean());
        assertEquals("最近订单快照不完整；待核对委托不得视为空委托。",result.path("truncationNote").asText());
    }
    @Test void switchingAccountsInvalidatesCachedCashFlows() {
        when(gateway.accountRevision()).thenReturn(1L, 1L, 2L, 2L);
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(
            mapper.createArrayNode().add(bill("1","2","3","12","-1")),
            mapper.createArrayNode().add(bill("2","2","3","-3","-1")));
        assertEquals(11,service.income().path("netRealizedPnl").asInt());
        assertEquals(-4,service.income().path("netRealizedPnl").asInt());
    }

    @Test void netModeOffsetUsesSignedCloseBillOnceAndKeepsTransfersSeparate() {
        var rows = mapper.createArrayNode().add(bill("1","2","3","0","-0.05"))
                .add(bill("2","2","5","-4.2","-0.07"));
        rows.add(rows.get(1));
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(rows);
        when(gateway.transferBills(anyLong(),anyLong(),isNull())).thenReturn(
                mapper.createArrayNode().add(transfer("3","11","1000")));
        var result = service.income();
        assertEquals(-4.32,result.path("netRealizedPnl").asDouble());
        assertEquals(1000,result.at("/transfers/transferIn").asDouble());
        assertEquals(0,result.at("/transfers/transferOut").asDouble());
        assertEquals(1000,result.at("/transfers/netExternalFlow").asDouble());
        assertEquals(3,result.path("totalBillCount").asInt());
    }

    @Test void transferInOutAndTradingIncomeReconcileBySignedBalanceChange() {
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(mapper.createArrayNode()
                .add(bill("1","2","3","100","-2"))
                .add(bill("2","8","173","-3","0")));
        var transfers = mapper.createArrayNode().add(transfer("3","11","1000"))
                .add(transfer("4","12","-300"));
        transfers.add(transfers.get(0));
        when(gateway.transferBills(anyLong(),anyLong(),isNull())).thenReturn(transfers);
        var result = service.income();
        assertTrue(result.path("complete").asBoolean());
        assertEquals(95,result.path("netRealizedPnl").asDouble());
        assertEquals(1000,result.at("/transfers/transferIn").asDouble());
        assertEquals(-300,result.at("/transfers/transferOut").asDouble());
        assertEquals(700,result.at("/transfers/netExternalFlow").asDouble());
        assertEquals(2,result.at("/transfers/billCount").asInt());
        assertEquals(4,result.path("totalBillCount").asInt());
        assertEquals(1,result.path("duplicateIgnoredCount").asInt());
        assertEquals(795,result.at("/reconciliation/reportedBalanceChange").asDouble());
        assertEquals(0,result.at("/reconciliation/unexplainedBalanceChange").asDouble());
        assertEquals(0,result.at("/reconciliation/difference").asDouble());
        assertTrue(result.at("/reconciliation/balanceReconciled").asBoolean());
        assertTrue(result.at("/reconciliation/billSetDigest").asText().matches("sha256:[0-9a-f]{64}"));
    }

    @Test void unknownBillTypeMakesAmountsUnavailableButKeepsDifferenceTraceable() {
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(mapper.createArrayNode()
                .add(bill("1","2","3","10","-1"))
                .add(bill("2","6","0","0","0").put("balChg","50")));
        var result = service.income();
        assertFalse(result.path("complete").asBoolean());
        assertTrue(result.path("netRealizedPnl").isNull());
        assertTrue(result.path("transfers").path("transferIn").isNull());
        assertFalse(result.has("calendar"));
        assertEquals(1,result.path("unclassifiedBillCount").asInt());
        assertEquals(50,result.at("/reconciliation/unexplainedBalanceChange").asDouble());
        assertFalse(result.at("/reconciliation/balanceReconciled").asBoolean());
        assertTrue(result.at("/reconciliation/billSetDigest").asText().startsWith("sha256:"));
    }

    @Test void perRowBalanceMismatchMakesAmountsUnavailable() {
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(mapper.createArrayNode()
                .add(bill("1","2","3","10","-1").put("balChg","12")));
        var result = service.income();
        assertFalse(result.path("complete").asBoolean());
        assertTrue(result.path("netRealizedPnl").isNull());
        assertEquals(3,result.at("/reconciliation/unexplainedBalanceChange").asDouble());
    }

    @Test void opposingPerRowMismatchesCannotCancelOut() {
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(mapper.createArrayNode()
                .add(bill("1","2","3","10","-1").put("balChg","12"))
                .add(bill("2","2","5","10","-1").put("balChg","6")));
        var result = service.income();
        assertFalse(result.path("complete").asBoolean());
        assertTrue(result.path("netRealizedPnl").isNull());
        assertEquals(0,result.at("/reconciliation/unexplainedBalanceChange").asDouble());
        assertEquals(2,result.at("/reconciliation/rowBalanceDifferenceCount").asInt());
        assertFalse(result.at("/reconciliation/balanceReconciled").asBoolean());
    }

    @Test void unknownBillWithoutBalanceChangeCannotBecomeZero() {
        var unknown = bill("1","6","0","0","0");
        unknown.remove("balChg");
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(mapper.createArrayNode().add(unknown));
        var result = service.income();
        assertFalse(result.path("complete").asBoolean());
        assertFalse(result.at("/reconciliation/balanceComplete").asBoolean());
        assertTrue(result.at("/reconciliation/unexplainedBalanceChange").isNull());
        assertEquals(1,result.path("unclassifiedBillCount").asInt());
    }

    @Test void recognizedBillWithoutBalanceChangeFailsClosed() {
        var trade = bill("1","2","3","10","-1");
        trade.remove("balChg");
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(mapper.createArrayNode().add(trade));
        assertThrows(ResponseStatusException.class,service::income);
    }

    @Test void unknownTransferSubtypeCannotBecomeZeroOrTradingIncome() {
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(mapper.createArrayNode());
        when(gateway.transferBills(anyLong(),anyLong(),isNull())).thenReturn(
                mapper.createArrayNode().add(transfer("1","13","100")));
        var result = service.income();
        assertFalse(result.path("complete").asBoolean());
        assertTrue(result.path("netRealizedPnl").isNull());
        assertTrue(result.path("transfers").path("transferIn").isNull());
        assertEquals(1,result.path("unclassifiedBillCount").asInt());
        assertEquals(100,result.at("/reconciliation/unexplainedBalanceChange").asDouble());
    }

    @Test void invalidTransferSignIsRejected() {
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(mapper.createArrayNode());
        when(gateway.transferBills(anyLong(),anyLong(),isNull())).thenReturn(
                mapper.createArrayNode().add(transfer("1","12","100")));
        assertThrows(ResponseStatusException.class,service::income);
    }

    @Test void conflictingTransferDuplicateIsRejected() {
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(mapper.createArrayNode());
        when(gateway.transferBills(anyLong(),anyLong(),isNull())).thenReturn(mapper.createArrayNode()
                .add(transfer("1","11","100")).add(transfer("1","11","200")));
        assertThrows(ResponseStatusException.class,service::income);
    }

    @Test void identicalTransferAcrossBothFeedsIsCountedOnce() {
        var row = transfer("1","11","1000").put("instType","SWAP");
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(mapper.createArrayNode().add(row));
        when(gateway.transferBills(anyLong(),anyLong(),isNull())).thenReturn(mapper.createArrayNode().add(row));
        var result = service.income();
        assertTrue(result.path("complete").asBoolean());
        assertEquals(1,result.path("totalBillCount").asInt());
        assertEquals(1,result.path("duplicateIgnoredCount").asInt());
        assertEquals(1000,result.at("/transfers/transferIn").asDouble());
    }

    @Test void transferPaginationUsesLastBillIdAndStopsOnlyOnShortPage() {
        var first = mapper.createArrayNode();
        for (int index = 1; index <= 100; index++) first.add(transfer("" + index,"11","1"));
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(mapper.createArrayNode());
        when(gateway.transferBills(anyLong(),anyLong(),isNull())).thenReturn(first);
        when(gateway.transferBills(anyLong(),anyLong(),eq("100")))
                .thenReturn(mapper.createArrayNode().add(transfer("101","12","-200")));
        var result = service.income();
        assertTrue(result.path("complete").asBoolean());
        assertEquals(100,result.at("/transfers/transferIn").asDouble());
        assertEquals(-200,result.at("/transfers/transferOut").asDouble());
        assertEquals(101,result.path("transferBillCount").asInt());
        verify(gateway).transferBills(anyLong(),anyLong(),eq("100"));
    }

    @Test void incomeAndTransferQueriesShareTheFiftyPageBudget() {
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(mapper.createArrayNode());
        when(gateway.transferBills(anyLong(),anyLong(),nullable(String.class))).thenAnswer(call -> {
            String cursor = call.getArgument(2);
            int offset = cursor == null ? 0 : Integer.parseInt(cursor);
            var rows = mapper.createArrayNode();
            for (int index = 1; index <= 100; index++) rows.add(transfer("" + (offset + index),"11","1"));
            return rows;
        });
        var result = service.income();
        assertFalse(result.path("complete").asBoolean());
        assertTrue(result.at("/reconciliation/incomeScanComplete").asBoolean());
        assertFalse(result.at("/reconciliation/transferScanComplete").asBoolean());
        assertTrue(result.at("/transfers/transferIn").isNull());
        assertTrue(result.at("/reconciliation/billSetDigest").isNull());
        verify(gateway,times(49)).transferBills(anyLong(),anyLong(),any());
    }

    @Test void billDigestIgnoresPageOrderAndChangesWithEconomicData() {
        var first = bill("1","2","3","10","-0.5");
        var second = bill("2","8","173","-2","0");
        var digest = serviceFor(mapper.createArrayNode().add(first).add(second)).income()
                .at("/reconciliation/billSetDigest").asText();
        assertEquals(digest,serviceFor(mapper.createArrayNode().add(second).add(first)).income()
                .at("/reconciliation/billSetDigest").asText());
        var changed = bill("2","8","173","-2.5","0");
        assertNotEquals(digest,serviceFor(mapper.createArrayNode().add(first).add(changed)).income()
                .at("/reconciliation/billSetDigest").asText());
    }
    @Test void conflictingDuplicateCannotProduceAnAmount() {
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(mapper.createArrayNode()
                .add(bill("1","2","5","-4","0")).add(bill("1","2","5","4","0")));
        assertThrows(ResponseStatusException.class, service::income);
    }
    @Test void malformedRequiredMoneyNeverBecomesZeroProfit() {
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(mapper.createArrayNode().add(bill("1","2","3","bad","-2")));
        assertThrows(ResponseStatusException.class,service::income);
    }
    @Test void paginationUsesLastBillIdAndStopsOnlyOnShortPage() {
        var first=mapper.createArrayNode();for(int i=1;i<=100;i++)first.add(bill(""+i,"2","3","1","-0.1"));
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(first);
        when(gateway.incomeBills(anyLong(),anyLong(),eq("100"))).thenReturn(mapper.createArrayNode().add(bill("101","8","173","-5","0")));
        assertEquals(85,service.income().path("netRealizedPnl").asDouble());
    }
    @Test void cappedHistoryMustNotMasqueradeAsCompleteIncome() {
        when(gateway.incomeBills(anyLong(),anyLong(),any())).thenAnswer(call->{int offset=call.getArgument(2)==null?0:Integer.parseInt(call.getArgument(2));var rows=mapper.createArrayNode();for(int i=1;i<=100;i++)rows.add(bill(""+(offset+i),"2","3","1","0"));return rows;});
        var result=service.income();assertFalse(result.path("complete").asBoolean());assertTrue(result.path("netRealizedPnl").isNull());
        assertFalse(result.has("calendar"));
        for (String key : java.util.List.of("grossRealizedPnl","tradingFees","fundingPnl"))
            assertTrue(result.path(key).isNull());
        assertTrue(result.at("/transfers/transferIn").isNull());
        assertTrue(result.at("/reconciliation/unexplainedBalanceChange").isNull());
        assertTrue(result.at("/reconciliation/billSetDigest").isNull());
        assertFalse(result.at("/reconciliation/incomeScanComplete").asBoolean());
    }
    @Test void accountsWithMoreThanFiveHundredBillsStillReconcile() {
        when(gateway.incomeBills(anyLong(), anyLong(), any())).thenAnswer(call -> {
            String cursor = call.getArgument(2);
            int offset = cursor == null ? 0 : Integer.parseInt(cursor);
            var rows = mapper.createArrayNode();
            if (offset == 600) return rows.add(bill("601", "8", "173", "-5", "0"));
            for (int index = 1; index <= 100; index++) rows.add(bill(Integer.toString(offset + index), "2", "3", "1", "-0.1"));
            return rows;
        });
        var result = service.income();
        assertTrue(result.path("complete").asBoolean());
        assertEquals(601, result.path("billCount").asInt());
        assertEquals(535, result.path("netRealizedPnl").asDouble());
        verify(gateway, times(7)).incomeBills(anyLong(), anyLong(), any());
    }
    @Test void realIncomeKeepsItsOwnGatewayLedgerCacheAndScope() {
        var realGateway = mock(OkxTradingGateway.class);
        var realRepository = mock(QuantLiveRepository.class);
        var real = new QuantIncomeService(realGateway, mapper, Clock.fixed(now, ZoneOffset.UTC), realRepository,
                OkxTradingEnvironment.REAL);
        when(realGateway.incomeBills(anyLong(), anyLong(), isNull())).thenReturn(mapper.createArrayNode()
                .add(bill("2", "8", "173", "-3", "0").put("instId", "BTC-USDT-SWAP").put("mgnMode", "isolated")));
        when(realGateway.transferBills(anyLong(), anyLong(), isNull())).thenReturn(mapper.createArrayNode());
        when(realGateway.state()).thenReturn(mapper.createObjectNode());
        assertEquals("REAL", real.income().path("environment").asText());
        assertEquals(-3, real.income().path("netRealizedPnl").asDouble());
        assertEquals("REAL_STRATEGIES_7D", real.strategyIncome().path("scope").asText());
        verify(realRepository).incomeSessions();
        verify(realGateway, times(1)).incomeBills(anyLong(), anyLong(), isNull());
        verify(realGateway, times(1)).transferBills(anyLong(), anyLong(), isNull());
        verifyNoInteractions(gateway);
    }

    QuantIncomeService serviceFor(JsonNode incomeRows) {
        var localGateway = mock(OKXDemoGateway.class);
        when(localGateway.incomeBills(anyLong(),anyLong(),nullable(String.class))).thenReturn(incomeRows);
        when(localGateway.transferBills(anyLong(),anyLong(),nullable(String.class)))
                .thenReturn(mapper.createArrayNode());
        return new QuantIncomeService(localGateway,mapper,Clock.fixed(now,ZoneOffset.UTC));
    }
}
