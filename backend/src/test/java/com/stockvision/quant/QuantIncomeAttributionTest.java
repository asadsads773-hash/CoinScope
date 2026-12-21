package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class QuantIncomeAttributionTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private static final String BTC = "BTC-USDT-SWAP";
    private static final String ETH = "ETH-USDT-SWAP";
    private static final Instant FROM = Instant.parse("2026-12-11T00:00:00Z");
    private static final Instant AS_OF = Instant.parse("2026-12-18T00:00:00Z");
    private static final long TS = AS_OF.minusSeconds(3600).toEpochMilli();

    @Test void oneOrderWithMultipleFillsTracesEveryBillToTheSameStrategyVersion() {
        var instance = instance("s1", "v1", "双均线 v1", BTC, new BigDecimal("0"));
        var bills = List.of(
                tradeBill("101", BTC, "o1", "10", "-0.1", "100", "1"),
                tradeBill("102", BTC, "o1", "20", "-0.1", "101", "1"),
                tradeBill("103", BTC, "o1", "-5", "-0.1", "102", "1"));
        var fills = List.of(
                fill("101", "t1", "o1", "c1", BTC, "LONG", "100", "1", "10", "-0.1"),
                fill("102", "t2", "o1", "c1", BTC, "LONG", "101", "1", "20", "-0.1"),
                fill("103", "t3", "o1", "c1", BTC, "LONG", "102", "1", "-5", "-0.1"));
        var report = report(bills, fills, List.of(instance),
                List.of(new QuantIncomeAttribution.OrderLink("o1", "c1", "s1")), account("24.7", "25", "-0.3", "0"));

        var items = report.path("items");
        assertEquals(3, items.size());
        for (var item : items) {
            assertEquals("STRATEGY", item.path("attributionKind").asText());
            assertEquals("s1", item.path("sessionId").asText());
            assertEquals("v1", item.path("strategyVersionId").asText());
            assertFalse(item.path("fillId").asText().isBlank());
            assertEquals("BUY", item.path("side").asText());
            assertEquals("LONG", item.path("direction").asText());
        }
        var strategy = report.at("/dimensions/strategy");
        assertEquals(1, strategy.path("rows").size());
        assertEquals("双均线 v1", strategy.at("/rows/0/strategyName").asText());
        assertEquals("24.7", strategy.at("/rows/0/netRealizedPnl").decimalValue().toPlainString());
        assertEquals(3, strategy.at("/rows/0/billCount").asInt());
        assertTrue(strategy.path("reconciles").asBoolean());
        assertEquals(3, report.path("dimensions").size());
        assertDimensionsReconcile(report, "24.7");
    }

    @Test void closingLongAndShortKeepPositionDirectionSeparateFromBuySellSide() {
        var instance = instance("s1", "v1", "双向策略", BTC, new BigDecimal("0"));
        var bills = List.of(
                tradeBill("801", TS, BTC, "close-long", "5", "8", "-0.1", "100", "1"),
                tradeBill("802", TS + 1, BTC, "close-short", "6", "2", "-0.1", "101", "1"));
        var fills = List.of(
                fill("801", "t1", "close-long", "c1", BTC, "SHORT", "100", "1", "8", "-0.1"),
                fill("802", "t2", "close-short", "c2", BTC, "LONG", "101", "1", "2", "-0.1"));
        var report = report(bills, fills, List.of(instance),
                List.of(new QuantIncomeAttribution.OrderLink("close-long", "c1", "s1"),
                        new QuantIncomeAttribution.OrderLink("close-short", "c2", "s1")),
                account("9.8", "10", "-0.2", "0"));

        var closeLong = itemByBill(report.path("items"), "801");
        var closeShort = itemByBill(report.path("items"), "802");
        assertEquals("CLOSE", closeLong.path("positionEffect").asText());
        assertEquals("SELL", closeLong.path("side").asText());
        assertEquals("LONG", closeLong.path("direction").asText());
        assertEquals("CLOSE", closeShort.path("positionEffect").asText());
        assertEquals("BUY", closeShort.path("side").asText());
        assertEquals("SHORT", closeShort.path("direction").asText());
        var direction = report.at("/dimensions/direction");
        assertEquals("7.9", rowByKey(direction.path("rows"), "LONG")
                .path("netRealizedPnl").decimalValue().toPlainString());
        assertEquals("1.9", rowByKey(direction.path("rows"), "SHORT")
                .path("netRealizedPnl").decimalValue().toPlainString());
        assertEquals(2, direction.path("rows").size());
        assertDimensionsReconcile(report, "9.8");
    }

    @Test void exactBillIdIsConsumedFirstAndTheSameFillCannotServeAnotherBill() {
        var instance = instance("s1", "v1", "双均线", BTC, BigDecimal.ZERO);
        var bills = List.of(
                tradeBill("900", TS, BTC, "fallback-order", "3", "10", "-0.1", "100", "1"),
                tradeBill("901", TS + 1, BTC, "fallback-order", "3", "10", "-0.1", "100", "1"));
        var fills = List.of(fill("901", "t1", "fallback-order", "c1", BTC, "LONG",
                "100", "1", "10", "-0.1"));
        var report = report(bills, fills, List.of(instance),
                List.of(new QuantIncomeAttribution.OrderLink("fallback-order", "c1", "s1")),
                account("19.8", "20", "-0.2", "0"));

        assertEquals("STRATEGY", itemByBill(report.path("items"), "901").path("attributionKind").asText());
        var unmatched = itemByBill(report.path("items"), "900");
        assertEquals("UNMATCHED", unmatched.path("attributionKind").asText());
        assertEquals("FILL_ALREADY_CONSUMED", unmatched.path("reason").asText());
        assertEquals("10", unmatched.path("pnl").decimalValue().toPlainString());
        assertEquals("9.9", rowByKey(report.at("/dimensions/strategy/rows"), "v1")
                .path("netRealizedPnl").decimalValue().toPlainString());
        assertEquals("9.9", rowByKey(report.at("/dimensions/strategy/rows"), "UNMATCHED")
                .path("netRealizedPnl").decimalValue().toPlainString());
        assertDimensionsReconcile(report, "19.8");
    }

    @Test void uniqueUnusedFallbackFillIsConsumedAtMostOnce() {
        var instance = instance("s1", "v1", "双均线", BTC, BigDecimal.ZERO);
        var bills = List.of(
                tradeBill("911", TS, BTC, "same-order", "3", "10", "-0.1", "100", "1"),
                tradeBill("912", TS + 1, BTC, "same-order", "3", "10", "-0.1", "100", "1"));
        var fills = List.of(fill("", "t1", "same-order", "c1", BTC, "LONG",
                "100", "1", "10", "-0.1"));
        var report = report(bills, fills, List.of(instance),
                List.of(new QuantIncomeAttribution.OrderLink("same-order", "c1", "s1")),
                account("19.8", "20", "-0.2", "0"));

        assertEquals(1, report.path("items").findValues("attributionKind").stream()
                .filter(node -> "STRATEGY".equals(node.asText())).count());
        assertEquals(1, report.path("items").findValues("reason").stream()
                .filter(node -> "FILL_ALREADY_CONSUMED".equals(node.asText())).count());
        assertDimensionsReconcile(report, "19.8");
    }

    @Test void explicitFillConflictsRemainUnallocatedWithoutDroppingBills() {
        var instance = instance("s1", "v1", "双均线", BTC, BigDecimal.ZERO);
        var bills = List.of(
                tradeBill("921", TS, BTC, "price", "3", "10", "-0.1", "100", "1"),
                tradeBill("922", TS + 1, BTC, "qty", "3", "10", "-0.1", "101", "1"),
                tradeBill("923", TS + 2, BTC, "side", "3", "10", "-0.1", "102", "1"),
                tradeBill("924", TS + 3, BTC, "currency", "3", "10", "-0.1", "103", "1"));
        var fills = List.of(
                fill("921", "t1", "price", "c1", BTC, "LONG", "101", "1", "10", "-0.1"),
                fill("922", "t2", "qty", "c2", BTC, "LONG", "101", "2", "10", "-0.1"),
                fill("923", "t3", "side", "c3", BTC, "SHORT", "102", "1", "10", "-0.1"),
                fill("924", "t4", "currency", "c4", BTC, "LONG", "103", "1", "10", "-0.1", "BNB"));
        var links = List.of(
                new QuantIncomeAttribution.OrderLink("price", "c1", "s1"),
                new QuantIncomeAttribution.OrderLink("qty", "c2", "s1"),
                new QuantIncomeAttribution.OrderLink("side", "c3", "s1"),
                new QuantIncomeAttribution.OrderLink("currency", "c4", "s1"));
        var report = report(bills, fills, List.of(instance), links,
                account("39.6", "40", "-0.4", "0"));

        assertEquals("PRICE_CONFLICT", itemByBill(report.path("items"), "921").path("reason").asText());
        assertEquals("QUANTITY_CONFLICT", itemByBill(report.path("items"), "922").path("reason").asText());
        assertEquals("SIDE_CONFLICT", itemByBill(report.path("items"), "923").path("reason").asText());
        assertEquals("FILL_FEE_CURRENCY_CONFLICT",
                itemByBill(report.path("items"), "924").path("reason").asText());
        for (var item : report.path("items")) {
            assertEquals("UNMATCHED", item.path("attributionKind").asText());
            assertEquals("10", item.path("pnl").decimalValue().toPlainString());
        }
        assertEquals("0", report.at("/dimensions/strategy/attributedNet").decimalValue().toPlainString());
        assertEquals("39.6", report.at("/dimensions/strategy/unattributedNet").decimalValue().toPlainString());
        assertDimensionsReconcile(report, "39.6");
    }

    @Test void multipleVersionsOnTheSameContractStaySeparateAndUnsplitFundingIsListedAlone() {
        var first = instance("s1", "v1", "旧版 BTC", BTC, new BigDecimal("0"));
        var second = instance("s2", "v2", "新版 BTC", BTC, new BigDecimal("0"));
        var bills = List.of(
                tradeBill("201", BTC, "o1", "10", "-1", "100", "1"),
                tradeBill("202", BTC, "o2", "4", "-0.5", "101", "1"),
                fundingBill("203", BTC, "-2"));
        var fills = List.of(
                fill("201", "t1", "o1", "c1", BTC, "LONG", "100", "1", "10", "-1"),
                fill("202", "t2", "o2", "c2", BTC, "LONG", "101", "1", "4", "-0.5"));
        var report = QuantIncomeAttribution.report(mapper, account("10.5", "14", "-1.5", "-2"), bills,
                fills, List.of(first, second),
                List.of(new QuantIncomeAttribution.OrderLink("o1", "c1", "s1"),
                        new QuantIncomeAttribution.OrderLink("o2", "c2", "s2")), FROM,
                null, 0, true);

        var strategyRows = report.at("/dimensions/strategy/rows");
        assertEquals(3, strategyRows.size());
        var v1 = rowByKey(strategyRows, "v1");
        var v2 = rowByKey(strategyRows, "v2");
        var funding = rowByKey(strategyRows, "FUNDING_UNALLOCATED");
        assertEquals("9", v1.path("netRealizedPnl").decimalValue().toPlainString());
        assertEquals("3.5", v2.path("netRealizedPnl").decimalValue().toPlainString());
        assertEquals("-2", funding.path("netRealizedPnl").decimalValue().toPlainString());
        assertEquals("FUNDING_MULTIPLE_STRATEGY_VERSIONS",
                itemByBill(report.path("items"), "203").path("reason").asText());
        assertDimensionsReconcile(report, "10.5");
    }

    @Test void fundingUsesReplayablePointInTimePositionNotCurrentPosition() {
        var instance = instance("s1", "v1", "唯一策略", BTC, new BigDecimal("5"));
        var basis = new QuantIncomeAttribution.PositionBasis("s1", BTC, FROM.plusSeconds(2),
                new BigDecimal("2"), BigDecimal.ZERO, true, "POSITION_SNAPSHOT");
        var report = QuantIncomeAttribution.report(mapper, account("-3", "0", "0", "-3"),
                List.of(fundingBill("601", BTC, "-3")), List.of(), List.of(instance), List.of(),
                List.of(basis), FROM, null, 0, true);
        var item = itemByBill(report.path("items"), "601");
        assertEquals("STRATEGY", item.path("attributionKind").asText());
        assertEquals("FUNDING_UNIQUE_STRATEGY", item.path("reason").asText());
        assertEquals("v1", item.path("strategyVersionId").asText());
        assertEquals("LONG", item.path("direction").asText());
        assertEquals("2", item.path("positionAtFunding").decimalValue().toPlainString());
        assertEquals("POSITION_SNAPSHOT", item.path("positionEvidenceSource").asText());

        var withoutSnapshot = QuantIncomeAttribution.report(mapper, account("-3", "0", "0", "-3"),
                List.of(fundingBill("602", BTC, "-3")), List.of(), List.of(instance), List.of(), FROM,
                null, 0, true);
        assertEquals("FUNDING_UNALLOCATED",
                itemByBill(withoutSnapshot.path("items"), "602").path("attributionKind").asText());
        assertEquals("FUNDING_NO_STRATEGY_POSITION",
                itemByBill(withoutSnapshot.path("items"), "602").path("reason").asText());
        assertDimensionsReconcile(withoutSnapshot, "-3");
    }

    @Test void fundingBeforeStrategyVersionIsNeverAssignedToThatVersion() {
        var late = new QuantIncomeAttribution.Instance("s1", "account", "double-ma", "晚到策略", BTC, "4H",
                "sha256:" + "c".repeat(64), "v1", AS_OF.minusSeconds(60), new BigDecimal("5"), false);
        var report = QuantIncomeAttribution.report(mapper, account("-3", "0", "0", "-3"),
                List.of(fundingBill("611", BTC, "-3")), List.of(), List.of(late), List.of(), FROM,
                null, 0, true);
        var item = itemByBill(report.path("items"), "611");
        assertEquals("FUNDING_UNALLOCATED", item.path("attributionKind").asText());
        assertEquals("FUNDING_VERSION_NOT_ACTIVE", item.path("reason").asText());
        assertTrue(item.path("sessionId").isNull());
        assertTrue(item.path("strategyVersionId").isNull());
        assertDimensionsReconcile(report, "-3");
    }

    @Test void missingPointInTimeEvidenceKeepsFundingUnallocatedDespiteCurrentPosition() {
        var old = new QuantIncomeAttribution.Instance("s1", "account", "double-ma", "旧策略", BTC, "4H",
                "sha256:" + "c".repeat(64), "v1", FROM.minusSeconds(60), new BigDecimal("9"), false);
        var report = QuantIncomeAttribution.report(mapper, account("-2", "0", "0", "-2"),
                List.of(fundingBill("621", BTC, "-2")), List.of(), List.of(old), List.of(), FROM,
                null, 0, true);
        assertEquals("FUNDING_POSITION_EVIDENCE_MISSING",
                itemByBill(report.path("items"), "621").path("reason").asText());
        assertDimensionsReconcile(report, "-2");
    }

    @Test void fundingReplayTracksMidWindowOpenAndClose() {
        var instance = instance("s1", "v1", "窗口策略", BTC, BigDecimal.ZERO);
        long openAt = AS_OF.minusSeconds(7200).toEpochMilli();
        long firstFundingAt = AS_OF.minusSeconds(3600).toEpochMilli();
        long closeAt = AS_OF.minusSeconds(1800).toEpochMilli();
        long secondFundingAt = AS_OF.minusSeconds(600).toEpochMilli();
        var bills = List.of(
                tradeBill("1001", openAt, BTC, "open", "3", "0", "-0.1", "100", "2"),
                fundingBill("1002", BTC, "-1", firstFundingAt),
                tradeBill("1003", closeAt, BTC, "close", "5", "10", "-0.2", "105", "2"),
                fundingBill("1004", BTC, "0.5", secondFundingAt));
        var fills = List.of(
                fill("1001", "t1", "open", "c1", BTC, "LONG", "100", "2", "0", "-0.1"),
                fill("1003", "t2", "close", "c2", BTC, "SHORT", "105", "2", "10", "-0.2"));
        var report = report(bills, fills, List.of(instance),
                List.of(new QuantIncomeAttribution.OrderLink("open", "c1", "s1"),
                        new QuantIncomeAttribution.OrderLink("close", "c2", "s1")),
                account("9.2", "10", "-0.3", "-0.5"));

        var firstFunding = itemByBill(report.path("items"), "1002");
        assertEquals("STRATEGY", firstFunding.path("attributionKind").asText());
        assertEquals("LONG", firstFunding.path("direction").asText());
        assertEquals("2", firstFunding.path("positionAtFunding").decimalValue().toPlainString());
        var secondFunding = itemByBill(report.path("items"), "1004");
        assertEquals("FUNDING_UNALLOCATED", secondFunding.path("attributionKind").asText());
        assertEquals("FUNDING_NO_STRATEGY_POSITION", secondFunding.path("reason").asText());
        assertEquals("UNATTRIBUTED", secondFunding.path("direction").asText());
        assertEquals("8.7", rowByKey(report.at("/dimensions/strategy/rows"), "v1")
                .path("netRealizedPnl").decimalValue().toPlainString());
        assertEquals("0.5", rowByKey(report.at("/dimensions/strategy/rows"), "FUNDING_UNALLOCATED")
                .path("netRealizedPnl").decimalValue().toPlainString());
        assertDimensionsReconcile(report, "9.2");
    }

    @Test void manualPositionAtFundingTimeBlocksAttributionEvenWhenStrategyAlsoHoldsPosition() {
        var instance = instance("s1", "v1", "唯一策略", BTC, BigDecimal.ZERO);
        long openAt = AS_OF.minusSeconds(7200).toEpochMilli();
        long manualAt = AS_OF.minusSeconds(5000).toEpochMilli();
        long fundingAt = AS_OF.minusSeconds(3600).toEpochMilli();
        var bills = List.of(
                tradeBill("1101", openAt, BTC, "strategy-open", "3", "0", "0", "100", "1"),
                tradeBill("1102", manualAt, BTC, "manual-open", "3", "0", "0", "101", "1"),
                fundingBill("1103", BTC, "-2", fundingAt));
        var fills = List.of(
                fill("1101", "t1", "strategy-open", "c1", BTC, "LONG", "100", "1", "0", "0"),
                fill("1102", "t2", "manual-open", "manual-c", BTC, "LONG", "101", "1", "0", "0"));
        var report = report(bills, fills, List.of(instance),
                List.of(new QuantIncomeAttribution.OrderLink("strategy-open", "c1", "s1")),
                account("-2", "0", "0", "-2"));
        assertEquals("FUNDING_EXTERNAL_ACTIVITY",
                itemByBill(report.path("items"), "1103").path("reason").asText());
        assertEquals("MANUAL", itemByBill(report.path("items"), "1102").path("attributionKind").asText());
        assertDimensionsReconcile(report, "-2");
    }

    @Test void manualTradesAndUnknownAttributionAreSeparateAndKeepTheDimensionBalanced() {
        var bills = List.of(
                tradeBill("301", BTC, "manual-order", "5", "0", "100", "1"),
                tradeBill("302", BTC, "missing-order", "-2", "0", null, null));
        var fills = List.of(fill("301", "t1", "manual-order", "manual-client", BTC,
                "SHORT", "100", "1", "5", "0"));
        var report = report(bills, fills, List.of(), List.of(), account("3", "3", "0", "0"));

        var strategy = report.at("/dimensions/strategy");
        assertEquals("0", strategy.path("attributedNet").decimalValue().toPlainString());
        assertEquals("3", strategy.path("unattributedNet").decimalValue().toPlainString());
        assertEquals("5", rowByKey(strategy.path("rows"), "MANUAL")
                .path("netRealizedPnl").decimalValue().toPlainString());
        assertEquals("-2", rowByKey(strategy.path("rows"), "UNMATCHED")
                .path("netRealizedPnl").decimalValue().toPlainString());
        assertEquals("LONG", itemByBill(report.path("items"), "301").path("direction").asText());
        assertEquals("SELL", itemByBill(report.path("items"), "301").path("side").asText());
        assertEquals("FILL_NOT_FOUND", itemByBill(report.path("items"), "302").path("reason").asText());
        assertDimensionsReconcile(report, "3");
    }

    @Test void conflictingBillNumberIsRejectedInsteadOfBecomingAProfit() {
        var bills = List.of(
                tradeBill("401", BTC, "o1", "10", "-0.1", "100", "1"),
                tradeBill("401", BTC, "o1", "99", "-0.1", "100", "1"));
        var fills = List.of(fill("401", "t1", "o1", "c1", BTC, "LONG", "100", "1", "10", "-0.1"));
        assertThrows(IllegalStateException.class, () -> report(bills, fills,
                List.of(instance("s1", "v1", "A", BTC, BigDecimal.ZERO)),
                List.of(new QuantIncomeAttribution.OrderLink("o1", "c1", "s1")), account("99.9", "99", "-0.1", "0")));
    }

    @Test void duplicateOrderOwnershipIsAnExplicitConflictRatherThanGuessing() {
        var first = instance("s1", "v1", "A", BTC, BigDecimal.ZERO);
        var second = instance("s2", "v2", "B", BTC, BigDecimal.ZERO);
        var bills = List.of(tradeBill("501", BTC, "same-order", "10", "-0.1", "100", "1"));
        var fills = List.of(fill("501", "t1", "same-order", "same-client", BTC, "LONG",
                "100", "1", "10", "-0.1"));
        var report = report(bills, fills, List.of(first, second),
                List.of(new QuantIncomeAttribution.OrderLink("same-order", "same-client", "s1"),
                        new QuantIncomeAttribution.OrderLink("same-order", "same-client", "s2")),
                account("9.9", "10", "-0.1", "0"));
        assertEquals("UNMATCHED", report.at("/items/0/attributionKind").asText());
        assertEquals("ORDER_OWNERSHIP_CONFLICT", report.at("/items/0/reason").asText());
        assertDimensionsReconcile(report, "9.9");
    }

    @Test void aMarketWithManualFlowsIsNotClaimedAsFullyAttributed() {
        var instance = instance("s1", "v1", "双均线", BTC, BigDecimal.ZERO);
        var bills = List.of(
                tradeBill("701", BTC, "o1", "10", "-1", "100", "1"),
                tradeBill("702", BTC, "manual-order", "5", "0", "101", "1"));
        var fills = List.of(
                fill("701", "t1", "o1", "c1", BTC, "LONG", "100", "1", "10", "-1"),
                fill("702", "t2", "manual-order", "manual-client", BTC, "LONG", "101", "1", "5", "0"));
        var report = report(bills, fills, List.of(instance),
                List.of(new QuantIncomeAttribution.OrderLink("o1", "c1", "s1")),
                account("14", "15", "-1", "0"));

        var market = rowByKey(report.at("/dimensions/market/rows"), BTC);
        assertFalse(market.path("attributed").asBoolean());
        assertEquals("14", market.path("netRealizedPnl").decimalValue().toPlainString());
        assertEquals("0", report.at("/dimensions/market/attributedNet").decimalValue().toPlainString());
        assertEquals("14", report.at("/dimensions/market/unattributedNet").decimalValue().toPlainString());
        assertEquals("9", rowByKey(report.at("/dimensions/strategy/rows"), "v1")
                .path("netRealizedPnl").decimalValue().toPlainString());
        assertTrue(rowByKey(report.at("/dimensions/strategy/rows"), "v1").path("attributed").asBoolean());
        assertDimensionsReconcile(report, "14");
    }

    private ObjectNode report(List<QuantIncomeAttribution.BillRow> bills, List<JsonNode> fills,
                              List<QuantIncomeAttribution.Instance> instances,
                              List<QuantIncomeAttribution.OrderLink> links, ObjectNode account) {
        return QuantIncomeAttribution.report(mapper, account, bills, fills, instances, links, FROM,
                "sha256:" + "a".repeat(64), 0, true);
    }

    private ObjectNode account(String net, String gross, String fees, String funding) {
        ObjectNode account = mapper.createObjectNode().put("currency", "USDT").put("environment", "DEMO")
                .put("from", FROM.toString()).put("asOf", AS_OF.toString())
                .put("asOfMillis", AS_OF.toEpochMilli()).put("complete", true)
                .put("netRealizedPnl", new BigDecimal(net)).put("grossRealizedPnl", new BigDecimal(gross))
                .put("tradingFees", new BigDecimal(fees)).put("fundingPnl", new BigDecimal(funding));
        account.putObject("reconciliation").put("billSetDigest", "sha256:" + "b".repeat(64));
        return account;
    }

    private QuantIncomeAttribution.BillRow tradeBill(String id, String inst, String order, String pnl,
                                                     String fee, String price, String size) {
        return tradeBill(id, TS, inst, order, "3", pnl, fee, price, size);
    }

    private QuantIncomeAttribution.BillRow tradeBill(String id, long ts, String inst, String order, String subType,
                                                     String pnl, String fee, String price, String size) {
        return new QuantIncomeAttribution.BillRow(id, ts, inst, order, "", "isolated", subType,
                true, false, new BigDecimal(pnl), new BigDecimal(fee), new BigDecimal(pnl).add(new BigDecimal(fee)),
                price == null ? null : new BigDecimal(price), size == null ? null : new BigDecimal(size));
    }

    private QuantIncomeAttribution.BillRow fundingBill(String id, String inst, String pnl) {
        return fundingBill(id, inst, pnl, TS);
    }

    private QuantIncomeAttribution.BillRow fundingBill(String id, String inst, String pnl, long ts) {
        return new QuantIncomeAttribution.BillRow(id, ts, inst, "", "", "isolated", "173",
                false, true, new BigDecimal(pnl), BigDecimal.ZERO, new BigDecimal(pnl), null, null);
    }

    private JsonNode fill(String billId, String tradeId, String orderId, String clientId, String inst,
                          String direction, String price, String volume, String pnl, String fee) {
        return fill(billId, tradeId, orderId, clientId, inst, direction, price, volume, pnl, fee, "USDT");
    }

    private JsonNode fill(String billId, String tradeId, String orderId, String clientId, String inst,
                          String direction, String price, String volume, String pnl, String fee,
                          String feeCurrency) {
        return mapper.createObjectNode().put("billId", billId).put("tradeId", tradeId)
                .put("orderId", orderId).put("clientOrderId", clientId).put("instId", inst)
                .put("direction", direction).put("price", new BigDecimal(price))
                .put("volume", new BigDecimal(volume)).put("realizedPnl", new BigDecimal(pnl))
                .put("fee", new BigDecimal(fee)).put("feeCcy", feeCurrency);
    }

    private QuantIncomeAttribution.Instance instance(String sessionId, String versionId, String name,
                                                     String inst, BigDecimal managed) {
        return new QuantIncomeAttribution.Instance(sessionId, "account", "double-ma", name, inst, "4H",
                "sha256:" + "c".repeat(64), versionId, FROM.plusSeconds(1), managed, false);
    }

    private static JsonNode rowByKey(JsonNode rows, String key) {
        for (var row : rows) if (key.equals(row.path("key").asText())) return row;
        fail("Missing row " + key);
        return null;
    }

    private static JsonNode itemByBill(JsonNode items, String billId) {
        for (var item : items) if (billId.equals(item.path("billId").asText())) return item;
        fail("Missing bill " + billId);
        return null;
    }

    private static void assertDimensionsReconcile(JsonNode report, String net) {
        for (String key : List.of("market", "direction", "strategy")) {
            var dimension = report.at("/dimensions/" + key);
            assertTrue(dimension.path("reconciles").asBoolean(), key);
            assertEquals(0, dimension.path("difference").decimalValue().signum(), key);
            assertEquals(0, dimension.path("totalNet").decimalValue().compareTo(new BigDecimal(net)), key);
            assertEquals(0, dimension.path("attributedNet").decimalValue()
                    .add(dimension.path("unattributedNet").decimalValue()).compareTo(new BigDecimal(net)), key);
        }
    }
}
