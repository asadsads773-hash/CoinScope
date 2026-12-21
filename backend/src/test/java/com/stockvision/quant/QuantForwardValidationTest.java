package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class QuantForwardValidationTest {
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant END = START.plusSeconds(90L * 86_400L);
    private static final String ACCOUNT = "demo-account";
    private static final String SESSION = "11111111-1111-1111-1111-111111111111";
    private static final String VERSION = "22222222-2222-2222-2222-222222222222";
    private static final String STRATEGY_DIGEST = "a".repeat(64);
    private static final String CONTENT_DIGEST = "b".repeat(64);

    @Test
    void twentyPartialCloseBillsOnOneOrderRemainOneClosedRoundTrip() {
        Fixture fixture = new Fixture();
        fixture.open("open-1", 20, "0", "0");
        fixture.closeMany("closing-order", 20, 1, "3", "0");
        QuantForwardValidation.Result result = evaluate(fixture, END);

        assertEquals(1, result.closedTradeCount());
        assertEquals(1, result.openingBillCount());
        assertEquals(20, result.closingFillCount());
        assertEquals(20, result.roundTrips().getFirst().closeFillCount());
        assertFalse(result.sampleSatisfied());
        assertEquals(QuantForwardValidation.Verdict.INSUFFICIENT_SAMPLE, result.verdict());
        assertFalse(result.passed());
    }

    @Test
    void partialClosesGroupAndOpeningFeeAffectsNetCostAndDrawdown() {
        Fixture fixture = new Fixture();
        fixture.open("open-1", 2, "0", "-1");
        fixture.close("close-1", 1, "3", "-1");
        fixture.close("close-2", 1, "3", "-1");
        QuantForwardValidation.Result result = evaluate(fixture, END);

        assertEquals(1, result.closedTradeCount());
        assertEquals(2, result.roundTrips().getFirst().closeFillCount());
        assertEquals(0, new BigDecimal("3").compareTo(result.netAfterCostUsdt()));
        assertEquals(0, new BigDecimal("3").compareTo(result.tradingCostsUsdt()));
        assertEquals(0, new BigDecimal("1").compareTo(result.realizedDrawdownUsdt()));
        assertTrue(result.integrityFailures().isEmpty());
    }

    @Test
    void openingFeeAloneIsCountedWithoutTreatingOpeningPnlAsProfit() {
        Fixture fixture = new Fixture();
        fixture.open("open-1", 1, "0", "-2");
        fixture.close("close-1", 1, "5", "-1");
        QuantForwardValidation.Result result = evaluate(fixture, END);

        assertEquals(0, new BigDecimal("2").compareTo(result.netAfterCostUsdt()));
        assertEquals(0, new BigDecimal("3").compareTo(result.tradingCostsUsdt()));
        assertEquals(0, new BigDecimal("2").compareTo(result.realizedDrawdownUsdt()));
        assertTrue(result.integrityFailures().isEmpty());
    }

    @Test
    void closeWithoutManagedOpenCannotCreateSample() {
        Fixture fixture = new Fixture();
        fixture.close("orphan", 1, "3", "-0.2");
        QuantForwardValidation.Result result = evaluate(fixture, END);

        assertEquals(0, result.closedTradeCount());
        assertEquals(1, result.excludedPreStartPositionCloseCount());
        assertTrue(result.integrityFailures().contains("CLOSE_WITHOUT_MANAGED_OPEN:BTC-USDT-SWAP"));
        assertFalse(result.passed());
    }

    @Test
    void reverseFillFailsClosedBecauseOneBillCannotAllocateFeeAcrossCloseAndOpen() {
        Fixture fixture = new Fixture();
        fixture.open("open-1", 1, "0", "0");
        fixture.rawFill("reverse", "reverse-order", "reverse-client", "SELL", "LONG", 2,
                "3", "-1", START.plusSeconds(200));
        QuantForwardValidation.Result result = evaluate(fixture, END);

        assertTrue(result.integrityFailures().stream()
                .anyMatch(reason -> reason.startsWith("REVERSE_FILL_COST_UNALLOCATABLE")));
        assertEquals(1, result.reverseFillCount());
        assertFalse(result.passed());
    }

    @Test
    void fundingIsIncludedOnlyWhenItHasOneManagedPositionAndCompleteAmounts() {
        Fixture fixture = new Fixture();
        fixture.open("open-1", 1, "0", "0");
        fixture.funding("funding-1", START.plusSeconds(100), "-0.5", "0",
                "-0.5", "USDT", true);
        fixture.close("close-1", 1, "3", "0");
        QuantForwardValidation.Result result = evaluate(fixture, END);

        assertEquals(1, result.fundingAttributedCount());
        assertEquals(0, result.fundingUnattributedCount());
        assertEquals(0, new BigDecimal("2.5").compareTo(result.netAfterCostUsdt()));
        assertTrue(result.integrityFailures().isEmpty());
    }

    @Test
    void unattributedFundingMissingFeeAndNonUsdtBillsNeverPass() {
        Fixture fixture = new Fixture();
        fixture.open("open-1", 1, "0", "0");
        fixture.funding("funding-missing-fee", START.plusSeconds(100), "-0.5", null,
                "-0.5", "USDT", false);
        fixture.funding("funding-no-position", START.plusSeconds(1000), "-0.2", "0",
                "-0.2", "USDT", true);
        fixture.close("close-1", 1, "3", "0");
        fixture.rawBill("eur-bill", START.plusSeconds(300), "2", "5", "EUR",
                "open-1", "open-client-1", "open-1", "0", "0", "0");
        QuantForwardValidation.Result result = evaluate(fixture, END);

        assertTrue(result.fundingUnattributedCount() >= 2);
        assertTrue(result.nonUsdtBillCount() >= 1);
        assertTrue(result.integrityFailures().contains("FUNDING_KEY_AMOUNT_MISSING:funding-missing-fee"));
        assertTrue(result.integrityFailures().contains("NON_USDT_BILL_UNVERIFIED:eur-bill:EUR"));
        assertFalse(result.passed());
    }

    @Test
    void preStartPositionOverlapMarksBaselineAmbiguous() {
        QuantForwardValidation.Position baselinePosition = new QuantForwardValidation.Position(
                "BTC-USDT-SWAP", "LONG", new BigDecimal("2"), new BigDecimal("100"));
        Fixture fixture = new Fixture(List.of(baselinePosition));
        fixture.open("open-1", 1, "0", "0");
        fixture.close("close-1", 2, "6", "0");
        QuantForwardValidation.Result result = evaluate(fixture, END);

        assertTrue(result.integrityFailures().contains("BASELINE_MANAGED_POSITION_OVERLAP:BTC-USDT-SWAP"));
        assertFalse(result.passed());
    }

    @Test
    void staleCurrentEvidenceKeepsHistoricalVerdictButCannotPassCurrently() {
        Fixture fixture = new Fixture();
        fixture.twentyCleanRoundTrips();
        QuantForwardValidation.Result result = QuantForwardValidation.evaluate(
                fixture.observation(), current(VERSION, STRATEGY_DIGEST, "RUNNING"),
                fixture.samples(), fixture.links(), fixture.fills, fixture.bills, List.of(),
                END.plusSeconds(86_401), END.plusSeconds(86_401), List.of());

        assertEquals(QuantForwardValidation.RunHealth.STALE, result.runHealth());
        assertEquals(20, result.closedTradeCount());
        assertFalse(result.passed());
        assertTrue(result.currentPassBlockedByStale());
        assertTrue(result.gaps().stream().anyMatch(gap -> "LATEST_SAMPLE_STALE".equals(gap.reason())));
    }

    @Test
    void stopFaultEventInsideSampledIntervalInvalidatesCoverage() {
        Fixture fixture = new Fixture();
        fixture.twentyCleanRoundTrips();
        Instant fault = START.plusSeconds(10L * 86_400L + 3600);
        QuantForwardValidation.Event event = new QuantForwardValidation.Event(fault,
                "SAMPLING_FAULT", "SAMPLING_FAULT", SESSION, "obs-1", VERSION, "c".repeat(64));
        List<QuantForwardValidation.Sample> samples = fixture.samplesWithEvents(List.of(event));
        QuantForwardValidation.Result result = QuantForwardValidation.evaluate(
                fixture.observation(), current(VERSION, STRATEGY_DIGEST, "RUNNING"),
                samples, fixture.links(), fixture.fills, fixture.bills, List.of(event),
                END, END, List.of());

        assertEquals(1, result.faultCount());
        assertFalse(result.durationSatisfied());
        assertFalse(result.passed());
        assertTrue(result.gaps().stream().anyMatch(gap ->
                "STOP_OR_FAULT_EVENT_IN_INTERVAL".equals(gap.reason())));
    }

    @Test
    void manualOtherAccountOtherEnvironmentOtherVersionAndDuplicatesAreClassified() {
        Fixture fixture = new Fixture();
        fixture.open("clean-open", 1, "0", "0");
        fixture.close("clean-close", 1, "3", "0");
        Instant at = START.plusSeconds(400);

        addExternal(fixture, "manual", ACCOUNT, "DEMO", SESSION, VERSION, false, at);
        addExternal(fixture, "other-account", "other-account", "DEMO", SESSION, VERSION, false,
                at.plusSeconds(1));
        addExternal(fixture, "real", ACCOUNT, "REAL", SESSION, VERSION, false, at.plusSeconds(2));
        addExternal(fixture, "other-instance", ACCOUNT, "DEMO", "other-session", VERSION, true,
                at.plusSeconds(3));
        addExternal(fixture, "other-version", ACCOUNT, "DEMO", SESSION, "other-version", true,
                at.plusSeconds(4));

        QuantForwardValidation.Fill duplicate = fixture.fills.getFirst();
        QuantForwardValidation.Bill duplicateBill = fixture.bills.getFirst();
        fixture.fills.add(duplicate);
        fixture.bills.add(duplicateBill);
        QuantForwardValidation.Result result = evaluate(fixture, END);

        assertTrue(result.integrityFailures().isEmpty(), result.integrityFailures().toString());
        assertTrue(result.excludedManualCount() >= 1);
        assertTrue(result.excludedOtherAccountCount() >= 1);
        assertTrue(result.excludedRealCount() >= 1);
        assertTrue(result.excludedOtherInstanceCount() >= 1);
        assertTrue(result.excludedOtherVersionCount() >= 1);
        assertTrue(result.duplicateIgnoredCount() >= 1);
    }

    @Test
    void conflictingDuplicateFillFailsClosed() {
        Fixture fixture = new Fixture();
        fixture.open("open-1", 1, "0", "0");
        fixture.close("close-1", 1, "3", "0");
        QuantForwardValidation.Fill original = fixture.fills.getFirst();
        fixture.fills.add(new QuantForwardValidation.Fill(original.environment(),
                original.accountId(), original.exchangeTradeId(), original.billId(),
                original.orderId(), original.clientOrderId(), original.instId(), original.side(),
                original.posSide(), original.size(), original.price().add(BigDecimal.ONE),
                original.fee(), original.feeCurrency(), original.realizedPnl(), original.fillAt()));
        QuantForwardValidation.Result result = evaluate(fixture, END);
        assertTrue(result.integrityFailures().stream()
                .anyMatch(reason -> reason.startsWith("CONFLICTING_DUPLICATE_FILL")));
        assertFalse(result.passed());
    }

    private QuantForwardValidation.Result evaluate(Fixture fixture, Instant now) {
        return QuantForwardValidation.evaluate(fixture.observation(),
                current(VERSION, STRATEGY_DIGEST, "RUNNING"), fixture.samples(),
                fixture.links(), fixture.fills, fixture.bills, List.of(), now, now, List.of());
    }

    private static void addExternal(Fixture fixture, String id, String account, String environment,
                                    String session, String version, boolean linked, Instant at) {
        String orderId = "external-order-" + id;
        String client = "external-client-" + id;
        String tradeId = "external-trade-" + id;
        String billId = "external-bill-" + id;
        if (linked) {
            fixture.links.add(new QuantForwardValidation.OrderLink(session, version,
                    STRATEGY_DIGEST, "BTC-USDT-SWAP", orderId, client, "LONG", false, "OPEN",
                    BigDecimal.ONE, BigDecimal.ONE, at.minusSeconds(1)));
        }
        BigDecimal pnl = new BigDecimal("2");
        fixture.fills.add(new QuantForwardValidation.Fill(environment, account, tradeId, billId,
                orderId, client, "BTC-USDT-SWAP", "BUY", "LONG", BigDecimal.ONE,
                new BigDecimal("100"), BigDecimal.ZERO, "USDT", pnl, at));
        fixture.bills.add(new QuantForwardValidation.Bill(billId, at, environment, account,
                "2", "3", "USDT", "BTC-USDT-SWAP", orderId, client, tradeId, pnl,
                BigDecimal.ZERO, pnl, BigDecimal.ONE, new BigDecimal("100")));
    }

    private static QuantForwardValidation.SessionState current(String version, String digest,
                                                               String status) {
        return new QuantForwardValidation.SessionState(status, END, version, digest);
    }

    private static final class Fixture {
        final List<QuantForwardValidation.Position> baselinePositions;
        final List<QuantForwardValidation.Fill> fills = new ArrayList<>();
        final List<QuantForwardValidation.Bill> bills = new ArrayList<>();
        final List<QuantForwardValidation.OrderLink> links = new ArrayList<>();
        int sequence;
        String lastOpenOrder = "open-order";
        String lastOpenClient = "open-client";

        Fixture() {
            this(List.of());
        }

        Fixture(List<QuantForwardValidation.Position> baselinePositions) {
            this.baselinePositions = baselinePositions;
        }

        void open(String id, int quantity, String pnl, String fee) {
            Instant at = START.plusSeconds(100 + sequence++);
            addOrder("open-order-" + id, "open-client-" + id, "LONG", false, at.minusSeconds(1));
            addFill(id, "open-order-" + id, "open-client-" + id, "BUY", "LONG",
                    quantity, pnl, fee, at);
            lastOpenOrder = "open-order-" + id;
            lastOpenClient = "open-client-" + id;
        }

        void close(String id, int quantity, String pnl, String fee) {
            Instant at = START.plusSeconds(100 + sequence++);
            addOrder("close-order-" + id, "close-client-" + id, "LONG", true, at.minusSeconds(1));
            addFill(id, "close-order-" + id, "close-client-" + id, "SELL", "LONG",
                    quantity, pnl, fee, at);
        }

        void closeMany(String orderId, int count, int quantityEach, String pnl, String fee) {
            addOrder(orderId, orderId + "-client", "LONG", true,
                    START.plusSeconds(100 + sequence));
            for (int index = 0; index < count; index++) {
                addFill(orderId + "-" + index, orderId, orderId + "-client", "SELL", "LONG",
                        quantityEach, pnl, fee, START.plusSeconds(101 + sequence++));
            }
        }

        void rawFill(String id, String orderId, String clientId, String side, String posSide,
                     int quantity, String pnl, String fee, Instant at) {
            addOrder(orderId, clientId, posSide,
                    false, at.minusSeconds(1));
            addFill(id, orderId, clientId, side, posSide, quantity, pnl, fee, at);
        }

        void addOrder(String orderId, String clientId, String posSide, boolean reduceOnly,
                      Instant createdAt) {
            links.add(new QuantForwardValidation.OrderLink(SESSION, VERSION, STRATEGY_DIGEST,
                    "BTC-USDT-SWAP", orderId, clientId, posSide, reduceOnly, "NONE",
                    new BigDecimal("20"), new BigDecimal("20"), createdAt));
        }

        void addFill(String id, String orderId, String clientId, String side, String posSide,
                     int quantity, String pnl, String fee, Instant at) {
            BigDecimal pnlValue = new BigDecimal(pnl);
            BigDecimal feeValue = new BigDecimal(fee);
            fills.add(new QuantForwardValidation.Fill("DEMO", ACCOUNT, "fill-" + id, "bill-" + id,
                    orderId, clientId, "BTC-USDT-SWAP", side, posSide,
                    new BigDecimal(quantity), new BigDecimal("100"), feeValue, "USDT",
                    pnlValue, at));
            bills.add(new QuantForwardValidation.Bill("bill-" + id, at, "DEMO", ACCOUNT,
                    "2", "3", "USDT", "BTC-USDT-SWAP", orderId, clientId, "bill-" + id,
                    pnlValue, feeValue, pnlValue.add(feeValue), new BigDecimal(quantity),
                    new BigDecimal("100")));
        }

        void funding(String id, Instant at, String pnl, String fee, String balance, String ccy,
                     boolean includeFee) {
            BigDecimal pnlValue = new BigDecimal(pnl);
            BigDecimal feeValue = fee == null ? null : new BigDecimal(fee);
            bills.add(new QuantForwardValidation.Bill(id, at, "DEMO", ACCOUNT, "8", "173",
                    ccy, "BTC-USDT-SWAP", "", "", "", pnlValue, includeFee ? feeValue : null,
                    new BigDecimal(balance), BigDecimal.ZERO, BigDecimal.ZERO));
        }

        void rawBill(String id, Instant at, String type, String subType, String ccy,
                     String orderId, String clientId, String fillId, String pnl, String fee,
                     String balance) {
            BigDecimal pnlValue = new BigDecimal(pnl);
            BigDecimal feeValue = new BigDecimal(fee);
            bills.add(new QuantForwardValidation.Bill(id, at, "DEMO", ACCOUNT, type, subType,
                    ccy, "BTC-USDT-SWAP", orderId, clientId, fillId, pnlValue, feeValue,
                    new BigDecimal(balance), BigDecimal.ONE, new BigDecimal("100")));
        }

        void twentyCleanRoundTrips() {
            for (int index = 0; index < 20; index++) {
                open("open-" + index, 1, "0", "0");
                close("close-" + index, 1, "3", "0");
            }
        }

        QuantForwardValidation.Observation observation() {
            QuantForwardValidation.Criteria criteria = new QuantForwardValidation.Criteria(
                    90, 20, new BigDecimal("1"), new BigDecimal("100"), new BigDecimal("100"),
                    86_400);
            String positionDigest = QuantForwardValidationStore.digestPositions(baselinePositions);
            String emptyDigest = QuantForwardValidation.sha256("EMPTY");
            QuantForwardValidation.Baseline baseline = new QuantForwardValidation.Baseline(
                    START, baselinePositions, positionDigest,
                    new com.fasterxml.jackson.databind.ObjectMapper()
                            .valueToTree(baselinePositions).toString(),
                    0, emptyDigest, 0, emptyDigest, "[]", "COMPLETE", START, START,
                    QuantForwardValidation.billSetDigest(List.of(), START), emptyDigest);
            return new QuantForwardValidation.Observation("obs-1", "DEMO", ACCOUNT, SESSION,
                    VERSION, STRATEGY_DIGEST, CONTENT_DIGEST, START.minusSeconds(60).toEpochMilli(),
                    "double-ma", "双均线", "BTC-USDT-SWAP", "4H", STRATEGY_DIGEST, START,
                    START.minusSeconds(60), "operator", criteria,
                    QuantForwardValidation.criteriaDigest(criteria),
                    QuantForwardValidation.EVIDENCE_MODEL_VERSION, baseline);
        }

        List<QuantForwardValidation.Sample> samples() {
            return samplesWithEvents(List.of());
        }

        List<QuantForwardValidation.Sample> samplesWithEvents(List<QuantForwardValidation.Event> events) {
            QuantForwardValidation.Observation observation = observation();
            List<QuantForwardValidation.Sample> result = new ArrayList<>();
            for (long seconds = 0; seconds <= 90L * 86_400L; seconds += 86_400L) {
                Instant at = START.plusSeconds(seconds);
                String eventDigest = QuantForwardValidation.eventSetDigest(events, at);
                int eventCount = (int) events.stream().filter(e -> !e.occurredAt().isAfter(at)).count();
                String fillDigest = QuantForwardValidation.fillSetDigest(fills, at);
                int fillCount = (int) fills.stream().filter(f -> !f.fillAt().isAfter(at)).count();
                String billDigest = QuantForwardValidation.billSetDigest(bills, at);
                int billCount = (int) bills.stream().filter(b -> !b.ts().isAfter(at)).count();
                String key = "k-" + seconds;
                String evidence = QuantForwardValidation.sampleEvidenceDigest(
                        observation.observationId(), at, key, "RUNNING", at, "COMPLETE",
                        START, at, VERSION, START, eventCount, eventDigest, fillCount, fillDigest,
                        billCount, billDigest, true, QuantForwardValidation.EVIDENCE_MODEL_VERSION);
                result.add(new QuantForwardValidation.Sample(at, key, "RUNNING", at, "COMPLETE",
                        START, at, VERSION, START, eventCount, eventDigest, fillCount, fillDigest,
                        billCount, billDigest, true, QuantForwardValidation.EVIDENCE_MODEL_VERSION,
                        evidence));
            }
            return result;
        }

        List<QuantForwardValidation.OrderLink> links() {
            return links;
        }
    }
}
