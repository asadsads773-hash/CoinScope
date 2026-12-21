package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Read-only attribution of settlement bills to fills, orders and frozen strategy versions.
 *
 * <p>Each dimension is reconciled independently against the same account net. The market,
 * direction and strategy totals must never be added to each other.</p>
 */
final class QuantIncomeAttribution {
    static final String KIND_STRATEGY = "STRATEGY";
    static final String KIND_MANUAL = "MANUAL";
    static final String KIND_UNMATCHED = "UNMATCHED";
    static final String KIND_FUNDING_UNALLOCATED = "FUNDING_UNALLOCATED";

    static final String REASON_ORDER_MATCHED = "ORDER_MATCHED";
    static final String REASON_FUNDING_UNIQUE = "FUNDING_UNIQUE_STRATEGY";
    static final String REASON_ORDER_NOT_OWNED = "ORDER_NOT_OWNED_BY_STRATEGY";
    static final String REASON_FILL_NOT_FOUND = "FILL_NOT_FOUND";
    static final String REASON_FILL_ALREADY_CONSUMED = "FILL_ALREADY_CONSUMED";
    static final String REASON_BILL_ORDER_CONFLICT = "BILL_ORDER_CONFLICT";
    static final String REASON_CLIENT_ORDER_CONFLICT = "CLIENT_ORDER_CONFLICT";
    static final String REASON_BILL_ID_CONFLICT = "BILL_ID_CONFLICT";
    static final String REASON_BILL_FILL_PNL_CONFLICT = "BILL_FILL_PNL_CONFLICT";
    static final String REASON_BILL_FILL_FEE_CONFLICT = "BILL_FILL_FEE_CONFLICT";
    static final String REASON_FILL_FEE_CURRENCY_CONFLICT = "FILL_FEE_CURRENCY_CONFLICT";
    static final String REASON_FILL_FEE_CURRENCY_UNKNOWN = "FILL_FEE_CURRENCY_UNKNOWN";
    static final String REASON_INSTRUMENT_CONFLICT = "INSTRUMENT_CONFLICT";
    static final String REASON_ORDER_OWNERSHIP_CONFLICT = "ORDER_OWNERSHIP_CONFLICT";
    static final String REASON_STRATEGY_INSTRUMENT_CONFLICT = "STRATEGY_INSTRUMENT_CONFLICT";
    static final String REASON_MULTIPLE_FILLS_AMBIGUOUS = "MULTIPLE_FILLS_AMBIGUOUS";
    static final String REASON_SIDE_CONFLICT = "SIDE_CONFLICT";
    static final String REASON_SIDE_UNKNOWN = "SIDE_UNKNOWN";
    static final String REASON_POSITION_DIRECTION_CONFLICT = "POSITION_DIRECTION_CONFLICT";
    static final String REASON_POSITION_DIRECTION_UNKNOWN = "POSITION_DIRECTION_UNKNOWN";
    static final String REASON_POSITION_EFFECT_CONFLICT = "POSITION_EFFECT_CONFLICT";
    static final String REASON_POSITION_EFFECT_UNKNOWN = "POSITION_EFFECT_UNKNOWN";
    static final String REASON_PRICE_CONFLICT = "PRICE_CONFLICT";
    static final String REASON_QUANTITY_CONFLICT = "QUANTITY_CONFLICT";
    static final String REASON_BILL_AMOUNT_CONFLICT = "BILL_AMOUNT_CONFLICT";
    static final String REASON_FUNDING_MULTIPLE = "FUNDING_MULTIPLE_STRATEGY_VERSIONS";
    static final String REASON_FUNDING_EXTERNAL = "FUNDING_EXTERNAL_ACTIVITY";
    static final String REASON_FUNDING_NO_POSITION = "FUNDING_NO_STRATEGY_POSITION";
    static final String REASON_FUNDING_VERSION_NOT_ACTIVE = "FUNDING_VERSION_NOT_ACTIVE";
    static final String REASON_FUNDING_POSITION_EVIDENCE_MISSING = "FUNDING_POSITION_EVIDENCE_MISSING";
    static final String REASON_FUNDING_POSITION_AMBIGUOUS = "FUNDING_POSITION_AMBIGUOUS";
    static final String REASON_FUNDING_INSTRUMENT_UNKNOWN = "FUNDING_INSTRUMENT_UNKNOWN";

    private static final Map<String, String> REASON_LABELS = Map.ofEntries(
            Map.entry(REASON_ORDER_MATCHED, "成交、委托与策略版本唯一匹配"),
            Map.entry(REASON_FUNDING_UNIQUE, "资金费发生时点持仓证据唯一归属"),
            Map.entry(REASON_ORDER_NOT_OWNED, "成交存在但委托不属于任何策略实例，按人工交易单列"),
            Map.entry(REASON_FILL_NOT_FOUND, "账单找不到唯一成交"),
            Map.entry(REASON_FILL_ALREADY_CONSUMED, "唯一候选成交已被其他账单消费"),
            Map.entry(REASON_BILL_ORDER_CONFLICT, "账单委托号与成交委托号冲突"),
            Map.entry(REASON_CLIENT_ORDER_CONFLICT, "账单客户委托号与成交客户委托号冲突"),
            Map.entry(REASON_BILL_ID_CONFLICT, "成交已明确绑定另一条账单"),
            Map.entry(REASON_BILL_FILL_PNL_CONFLICT, "账单盈亏与成交盈亏冲突"),
            Map.entry(REASON_BILL_FILL_FEE_CONFLICT, "账单手续费与成交手续费冲突"),
            Map.entry(REASON_FILL_FEE_CURRENCY_CONFLICT, "成交费用币种与 USDT 结算账单冲突"),
            Map.entry(REASON_FILL_FEE_CURRENCY_UNKNOWN, "成交缺少可验证的费用币种"),
            Map.entry(REASON_INSTRUMENT_CONFLICT, "账单合约与成交合约冲突"),
            Map.entry(REASON_ORDER_OWNERSHIP_CONFLICT, "同一委托编号对应多个策略实例或字段冲突"),
            Map.entry(REASON_STRATEGY_INSTRUMENT_CONFLICT, "策略实例合约与账单合约冲突"),
            Map.entry(REASON_MULTIPLE_FILLS_AMBIGUOUS, "同一委托多笔未消费成交且无法唯一匹配"),
            Map.entry(REASON_SIDE_CONFLICT, "账单开平类型与成交买卖侧冲突"),
            Map.entry(REASON_SIDE_UNKNOWN, "无法确认成交买卖侧"),
            Map.entry(REASON_POSITION_DIRECTION_CONFLICT, "账单开平类型与成交持仓方向冲突"),
            Map.entry(REASON_POSITION_DIRECTION_UNKNOWN, "无法确认持仓多空方向"),
            Map.entry(REASON_POSITION_EFFECT_CONFLICT, "账单开平类型与成交开平字段冲突"),
            Map.entry(REASON_POSITION_EFFECT_UNKNOWN, "无法确认开仓或平仓"),
            Map.entry(REASON_PRICE_CONFLICT, "账单价格与成交价格冲突"),
            Map.entry(REASON_QUANTITY_CONFLICT, "账单数量与成交数量冲突"),
            Map.entry(REASON_BILL_AMOUNT_CONFLICT, "账单盈亏、手续费与余额变动不自洽"),
            Map.entry(REASON_FUNDING_MULTIPLE, "资金费发生时点存在多个策略持仓，无法拆分"),
            Map.entry(REASON_FUNDING_EXTERNAL, "资金费发生时点存在人工或未归属持仓"),
            Map.entry(REASON_FUNDING_NO_POSITION, "资金费发生时点没有可确认的策略持仓"),
            Map.entry(REASON_FUNDING_VERSION_NOT_ACTIVE, "资金费发生时策略版本尚未生效"),
            Map.entry(REASON_FUNDING_POSITION_EVIDENCE_MISSING, "缺少资金费发生时点可重放的策略持仓证据"),
            Map.entry(REASON_FUNDING_POSITION_AMBIGUOUS, "资金费发生时点策略同时持有多空仓位"),
            Map.entry(REASON_FUNDING_INSTRUMENT_UNKNOWN, "资金费账单缺少合约，无法归属"));

    record BillRow(String billId, long ts, String instId, String orderId, String clientOrderId,
                   String marginMode, String subType, boolean trade, boolean funding,
                   BigDecimal pnl, BigDecimal fee, BigDecimal balanceChange,
                   BigDecimal price, BigDecimal size) { }

    record Instance(String sessionId, String accountId, String templateId, String strategyName, String instId,
                    String bar, String parametersDigest, String versionId, Instant frozenAt,
                    BigDecimal managedPosition, boolean flatReconciled) { }

    record OrderLink(String orderId, String clientOrderId, String sessionId) { }

    /**
     * A replay anchor for one strategy version. Long and short positions are deliberately
     * separate: closing a long is never represented as opening or closing a short.
     */
    record PositionBasis(String sessionId, String instId, Instant at, BigDecimal openingLong,
                         BigDecimal openingShort, boolean verified, String source) { }

    private static final class Totals {
        final String key, label, kind, instId, direction, sessionId, versionId, strategyName, templateId, bar,
                parametersDigest;
        final Instant frozenAt;
        final boolean attributed;
        BigDecimal gross = BigDecimal.ZERO, fees = BigDecimal.ZERO, funding = BigDecimal.ZERO;
        int count;

        Totals(String key, String label, String kind, String instId, String direction, String sessionId,
               String versionId, String strategyName, String templateId, String bar, String parametersDigest,
               Instant frozenAt, boolean attributed) {
            this.key = key;
            this.label = label;
            this.kind = kind;
            this.instId = instId;
            this.direction = direction;
            this.sessionId = sessionId;
            this.versionId = versionId;
            this.strategyName = strategyName;
            this.templateId = templateId;
            this.bar = bar;
            this.parametersDigest = parametersDigest;
            this.frozenAt = frozenAt;
            this.attributed = attributed;
        }

        void add(BigDecimal pnl, BigDecimal fee, boolean fundingBill) {
            if (fundingBill) funding = funding.add(pnl);
            else gross = gross.add(pnl);
            fees = fees.add(fee);
            count++;
        }

        BigDecimal net() {
            return gross.add(fees).add(funding);
        }
    }

    private static final class Item {
        final BillRow bill;
        String kind, reason, sessionId, versionId, strategyName, templateId, bar;
        String direction, side, positionEffect;
        String orderId, clientOrderId, fillId, matchSource;
        BigDecimal price, volume, positionAtFunding;
        String positionEvidenceAt, positionEvidenceSource;
        Instance instance;

        Item(BillRow bill) {
            this.bill = bill;
            this.orderId = bill.orderId();
            this.clientOrderId = bill.clientOrderId();
            this.matchSource = "NONE";
        }

        BigDecimal net() {
            return bill.pnl().add(bill.fee());
        }
    }

    private record TradeSemantics(String side, String positionDirection, String positionEffect) { }

    private record PositionReplay(BigDecimal longPosition, BigDecimal shortPosition, boolean valid) {
        boolean ambiguous() {
            return longPosition.signum() > 0 && shortPosition.signum() > 0;
        }

        boolean flat() {
            return longPosition.signum() == 0 && shortPosition.signum() == 0;
        }
    }

    private static final Set<String> KNOWN_SIDES = Set.of("BUY", "SELL");
    private static final Set<String> KNOWN_DIRECTIONS = Set.of("LONG", "SHORT");
    private static final Set<String> KNOWN_EFFECTS = Set.of("OPEN", "CLOSE");

    private QuantIncomeAttribution() { }

    static ObjectNode report(ObjectMapper mapper, ObjectNode account, List<BillRow> bills, List<JsonNode> fills,
                             List<Instance> instances, List<OrderLink> orderLinks, Instant from,
                             String fillSetDigest, int fillDuplicateIgnoredCount, boolean fillScanComplete) {
        List<PositionBasis> bases = new ArrayList<>();
        for (Instance instance : instances) {
            if (instance.frozenAt() != null && !instance.frozenAt().isBefore(from)) {
                bases.add(new PositionBasis(instance.sessionId(), instance.instId(), instance.frozenAt(),
                        BigDecimal.ZERO, BigDecimal.ZERO, true, "SESSION_CREATED_AT"));
            } else {
                bases.add(new PositionBasis(instance.sessionId(), instance.instId(), null, null, null,
                        false, "POSITION_EVIDENCE_UNAVAILABLE"));
            }
        }
        return report(mapper, account, bills, fills, instances, orderLinks, bases, from, fillSetDigest,
                fillDuplicateIgnoredCount, fillScanComplete);
    }

    static ObjectNode report(ObjectMapper mapper, ObjectNode account, List<BillRow> bills, List<JsonNode> fills,
                             List<Instance> instances, List<OrderLink> orderLinks, List<PositionBasis> positionBases,
                             Instant from, String fillSetDigest, int fillDuplicateIgnoredCount,
                             boolean fillScanComplete) {
        if (!account.path("complete").asBoolean(false) || !fillScanComplete) throw invalid();
        long begin = Instant.parse(account.path("from").asText()).toEpochMilli();
        long end = account.path("asOfMillis").asLong();
        if (begin != from.toEpochMilli()) throw invalid();
        BigDecimal accountNet = decimal(account.path("netRealizedPnl"));
        if (accountNet == null) throw invalid();
        String settlementCurrency = account.path("currency").asText("USDT");
        if (!"USDT".equals(settlementCurrency)) throw invalid();

        Map<String, Instance> instanceById = new LinkedHashMap<>();
        for (Instance instance : instances) {
            if (instanceById.putIfAbsent(instance.sessionId(), instance) != null) throw invalid();
        }
        Map<String, PositionBasis> basisBySession = new LinkedHashMap<>();
        for (PositionBasis basis : positionBases) {
            if (basis == null || basis.sessionId() == null || basis.sessionId().isBlank()) throw invalid();
            if (!instanceById.containsKey(basis.sessionId())) throw invalid();
            if (basisBySession.putIfAbsent(basis.sessionId(), basis) != null) throw invalid();
        }

        Map<String, JsonNode> fillByBill = new HashMap<>();
        Map<String, List<JsonNode>> fillsByOrder = new HashMap<>();
        Map<String, List<JsonNode>> fillsByClient = new HashMap<>();
        Map<String, JsonNode> fillByTrade = new HashMap<>();
        int duplicateFills = 0;
        for (JsonNode fill : fills) {
            String tradeId = fill.path("tradeId").asText("");
            if (tradeId.isBlank()) throw invalid();
            JsonNode previousTrade = fillByTrade.putIfAbsent(tradeId, fill);
            if (previousTrade != null) {
                if (!previousTrade.equals(fill)) throw invalid();
                duplicateFills++;
                continue;
            }
            String billId = fill.path("billId").asText("");
            if (!billId.isBlank()) {
                JsonNode previousBill = fillByBill.putIfAbsent(billId, fill);
                if (previousBill != null && !previousBill.equals(fill)) throw invalid();
            }
            String orderId = fill.path("orderId").asText("");
            if (!orderId.isBlank()) fillsByOrder.computeIfAbsent(orderId, ignored -> new ArrayList<>()).add(fill);
            String clientOrderId = fill.path("clientOrderId").asText("");
            if (!clientOrderId.isBlank())
                fillsByClient.computeIfAbsent(clientOrderId, ignored -> new ArrayList<>()).add(fill);
        }

        Map<String, Set<String>> ownersByOrder = new HashMap<>();
        Map<String, Set<String>> ownersByClient = new HashMap<>();
        for (OrderLink link : orderLinks) {
            if (!instanceById.containsKey(link.sessionId())) continue;
            if (link.orderId() != null && !link.orderId().isBlank())
                ownersByOrder.computeIfAbsent(link.orderId(), ignored -> new LinkedHashSet<>()).add(link.sessionId());
            if (link.clientOrderId() != null && !link.clientOrderId().isBlank())
                ownersByClient.computeIfAbsent(link.clientOrderId(), ignored -> new LinkedHashSet<>()).add(link.sessionId());
        }

        List<BillRow> orderedBills = new ArrayList<>(bills);
        orderedBills.sort(Comparator.comparingLong(BillRow::ts).thenComparing(BillRow::billId));
        Set<String> billIds = new HashSet<>();
        List<Item> tradeItems = new ArrayList<>();
        List<BillRow> fundingBills = new ArrayList<>();
        Set<String> consumedTrades = new HashSet<>();
        List<Item> fallbackItems = new ArrayList<>();

        for (BillRow bill : orderedBills) {
            if (!billIds.add(bill.billId())) throw invalid();
            if (bill.ts() < begin || bill.ts() > end) throw invalid();
            if (bill.funding()) {
                fundingBills.add(bill);
                continue;
            }
            if (!bill.trade()) throw invalid();
            JsonNode exact = fillByBill.get(bill.billId());
            if (exact != null) {
                consumedTrades.add(exact.path("tradeId").asText());
                tradeItems.add(bindTrade(bill, exact, "BILL_ID", ownersByOrder, ownersByClient,
                        instanceById, settlementCurrency));
            } else {
                fallbackItems.add(new Item(bill));
            }
        }

        for (Item item : fallbackItems) {
            FillChoice choice = chooseFallback(item.bill, fillsByOrder, fillsByClient, consumedTrades,
                    settlementCurrency);
            if (choice.fill() == null) {
                item.matchSource = "NONE";
                tradeItems.add(unmatched(item, choice.reason()));
                continue;
            }
            consumedTrades.add(choice.fill().path("tradeId").asText());
            tradeItems.add(bindTrade(item.bill, choice.fill(), "UNIQUE_UNUSED_FILL", ownersByOrder,
                    ownersByClient, instanceById, settlementCurrency));
        }

        List<Item> items = new ArrayList<>(tradeItems);
        for (BillRow bill : fundingBills) {
            items.add(fundingItem(bill, instances, basisBySession, tradeItems, begin));
        }
        items.sort(Comparator.comparingLong((Item item) -> item.bill.ts()).reversed()
                .thenComparing(item -> item.bill.billId(), Comparator.reverseOrder()));

        BigDecimal computed = items.stream().map(Item::net).reduce(BigDecimal.ZERO, BigDecimal::add);
        if (computed.compareTo(accountNet) != 0) throw invalid();

        ObjectNode result = mapper.createObjectNode()
                .put("currency", settlementCurrency)
                .put("scope", "INCOME_ATTRIBUTION_7D")
                .put("environment", account.path("environment").asText())
                .put("from", account.path("from").asText())
                .put("asOf", account.path("asOf").asText())
                .put("asOfMillis", end)
                .put("complete", true)
                .put("billCount", items.size())
                .put("tradeBillCount", items.stream().filter(item -> item.bill.trade()).count())
                .put("fundingBillCount", items.stream().filter(item -> item.bill.funding()).count())
                .put("netRealizedPnl", accountNet)
                .put("grossRealizedPnl", decimal(account.path("grossRealizedPnl")))
                .put("tradingFees", decimal(account.path("tradingFees")))
                .put("fundingPnl", decimal(account.path("fundingPnl")))
                .put("fillCount", fills.size())
                .put("fillDuplicateIgnoredCount", fillDuplicateIgnoredCount + duplicateFills)
                .put("fillScanComplete", true);
        if (fillSetDigest == null) result.putNull("fillSetDigest");
        else result.put("fillSetDigest", fillSetDigest);
        JsonNode billDigest = account.path("reconciliation").path("billSetDigest");
        if (billDigest.isTextual()) result.put("billSetDigest", billDigest.asText());
        else result.putNull("billSetDigest");

        result.set("dimensions", dimensions(mapper, items, accountNet));
        result.set("items", itemsArray(mapper, items));
        result.set("reasons", reasons(mapper, items));
        result.set("frozenVersions", versions(mapper, items, instanceById));
        result.put("message", "按市场、持仓方向和策略三个维度分别核对；每个维度都是已归因加未归因等于同窗账户净收益，不同维度之间不得相加。买卖侧与持仓多空分别记录，平多不会被计作做空。");
        return result;
    }

    private record FillChoice(JsonNode fill, String reason) { }

    private static FillChoice chooseFallback(BillRow bill, Map<String, List<JsonNode>> fillsByOrder,
                                             Map<String, List<JsonNode>> fillsByClient,
                                             Set<String> consumedTrades, String settlementCurrency) {
        LinkedHashMap<String, JsonNode> candidates = new LinkedHashMap<>();
        if (bill.orderId() != null && !bill.orderId().isBlank()) {
            for (JsonNode fill : fillsByOrder.getOrDefault(bill.orderId(), List.of()))
                candidates.putIfAbsent(fill.path("tradeId").asText(), fill);
        }
        if (bill.clientOrderId() != null && !bill.clientOrderId().isBlank()) {
            for (JsonNode fill : fillsByClient.getOrDefault(bill.clientOrderId(), List.of()))
                candidates.putIfAbsent(fill.path("tradeId").asText(), fill);
        }
        List<JsonNode> compatible = new ArrayList<>();
        boolean sawConsumed = false;
        String firstConflict = null;
        for (JsonNode fill : candidates.values()) {
            if (consumedTrades.contains(fill.path("tradeId").asText())) {
                sawConsumed = true;
                continue;
            }
            String conflict = conflict(bill, fill, settlementCurrency);
            if (conflict == null) compatible.add(fill);
            else if (firstConflict == null) firstConflict = conflict;
        }
        if (compatible.size() == 1) return new FillChoice(compatible.getFirst(), null);
        if (compatible.size() > 1) return new FillChoice(null, REASON_MULTIPLE_FILLS_AMBIGUOUS);
        if (firstConflict != null) return new FillChoice(null, firstConflict);
        if (sawConsumed) return new FillChoice(null, REASON_FILL_ALREADY_CONSUMED);
        return new FillChoice(null, REASON_FILL_NOT_FOUND);
    }

    private static String conflict(BillRow bill, JsonNode fill, String settlementCurrency) {
        String fillBillId = fill.path("billId").asText("");
        if (!fillBillId.isBlank() && !bill.billId().equals(fillBillId)) return REASON_BILL_ID_CONFLICT;
        String fillOrder = fill.path("orderId").asText("");
        if (!bill.orderId().isBlank() && !fillOrder.isBlank() && !bill.orderId().equals(fillOrder))
            return REASON_BILL_ORDER_CONFLICT;
        String fillClient = fill.path("clientOrderId").asText("");
        if (!bill.clientOrderId().isBlank() && !fillClient.isBlank() && !bill.clientOrderId().equals(fillClient))
            return REASON_CLIENT_ORDER_CONFLICT;
        if (!bill.instId().equals(fill.path("instId").asText(""))) return REASON_INSTRUMENT_CONFLICT;

        TradeSemantics semantics = semantics(bill, fill);
        if (KNOWN_SIDES.contains(semantics.side()) && KNOWN_SIDES.contains(fillSide(fill))
                && !semantics.side().equals(fillSide(fill))) return REASON_SIDE_CONFLICT;
        if (KNOWN_DIRECTIONS.contains(semantics.positionDirection())
                && KNOWN_DIRECTIONS.contains(fillPositionDirection(fill))
                && !semantics.positionDirection().equals(fillPositionDirection(fill)))
            return REASON_POSITION_DIRECTION_CONFLICT;
        if (KNOWN_EFFECTS.contains(semantics.positionEffect())
                && KNOWN_EFFECTS.contains(fillPositionEffect(fill))
                && !semantics.positionEffect().equals(fillPositionEffect(fill)))
            return REASON_POSITION_EFFECT_CONFLICT;

        BigDecimal fillPrice = decimal(fill.path("price"));
        if (bill.price() != null && (fillPrice == null || bill.price().compareTo(fillPrice) != 0))
            return REASON_PRICE_CONFLICT;
        BigDecimal fillVolume = decimal(fill.path("volume"));
        if (bill.size() != null && (fillVolume == null || bill.size().compareTo(fillVolume) != 0))
            return REASON_QUANTITY_CONFLICT;
        BigDecimal fillPnl = decimal(fill.path("realizedPnl"));
        if (fillPnl != null && bill.pnl().compareTo(fillPnl) != 0) return REASON_BILL_FILL_PNL_CONFLICT;
        if (fillPnl == null && bill.pnl().signum() != 0) return REASON_BILL_FILL_PNL_CONFLICT;
        BigDecimal fillFee = decimal(fill.path("fee"));
        if (fillFee != null && bill.fee().compareTo(fillFee) != 0) return REASON_BILL_FILL_FEE_CONFLICT;
        if (fillFee == null && bill.fee().signum() != 0) return REASON_BILL_FILL_FEE_CONFLICT;
        String fillFeeCurrency = fill.path("feeCcy").asText("");
        if (fillFeeCurrency.isBlank()) return REASON_FILL_FEE_CURRENCY_UNKNOWN;
        if (!settlementCurrency.equals(fillFeeCurrency)) return REASON_FILL_FEE_CURRENCY_CONFLICT;
        if (bill.balanceChange() != null
                && bill.balanceChange().compareTo(bill.pnl().add(bill.fee())) != 0)
            return REASON_BILL_AMOUNT_CONFLICT;
        return null;
    }

    private static Item bindTrade(BillRow bill, JsonNode fill, String source,
                                  Map<String, Set<String>> ownersByOrder,
                                  Map<String, Set<String>> ownersByClient,
                                  Map<String, Instance> instances, String settlementCurrency) {
        Item item = new Item(bill);
        item.matchSource = source;
        item.fillId = fill.path("tradeId").asText("");
        String fillOrder = fill.path("orderId").asText("");
        if (!fillOrder.isBlank()) item.orderId = fillOrder;
        String fillClient = fill.path("clientOrderId").asText("");
        if (!fillClient.isBlank()) item.clientOrderId = fillClient;
        item.price = decimal(fill.path("price"));
        item.volume = decimal(fill.path("volume"));

        String conflict = conflict(bill, fill, settlementCurrency);
        if (conflict != null) return unmatched(item, conflict);
        TradeSemantics semantics = semantics(bill, fill);
        item.side = semantics.side();
        item.positionEffect = semantics.positionEffect();
        item.direction = semantics.positionDirection();

        Set<String> owners = new LinkedHashSet<>();
        if (!bill.orderId().isBlank()) owners.addAll(ownersByOrder.getOrDefault(bill.orderId(), Set.of()));
        if (!fillOrder.isBlank()) owners.addAll(ownersByOrder.getOrDefault(fillOrder, Set.of()));
        if (!fillClient.isBlank()) owners.addAll(ownersByClient.getOrDefault(fillClient, Set.of()));
        if (!bill.clientOrderId().isBlank())
            owners.addAll(ownersByClient.getOrDefault(bill.clientOrderId(), Set.of()));
        if (owners.size() > 1) return unmatched(item, REASON_ORDER_OWNERSHIP_CONFLICT);
        if (owners.isEmpty()) {
            item.kind = KIND_MANUAL;
            item.reason = REASON_ORDER_NOT_OWNED;
            return item;
        }
        Instance instance = instances.get(owners.iterator().next());
        if (instance == null) return unmatched(item, REASON_ORDER_OWNERSHIP_CONFLICT);
        item.sessionId = instance.sessionId();
        item.versionId = instance.versionId();
        item.strategyName = instance.strategyName();
        item.templateId = instance.templateId();
        item.bar = instance.bar();
        item.instance = instance;
        if (!instance.instId().equals(bill.instId())) return unmatched(item, REASON_STRATEGY_INSTRUMENT_CONFLICT);
        if (!KNOWN_SIDES.contains(item.side)) return unmatched(item, REASON_SIDE_UNKNOWN);
        if (!KNOWN_DIRECTIONS.contains(item.direction)) return unmatched(item, REASON_POSITION_DIRECTION_UNKNOWN);
        if (!KNOWN_EFFECTS.contains(item.positionEffect)) return unmatched(item, REASON_POSITION_EFFECT_UNKNOWN);
        item.kind = KIND_STRATEGY;
        item.reason = REASON_ORDER_MATCHED;
        return item;
    }

    private static Item fundingItem(BillRow bill, List<Instance> instances,
                                    Map<String, PositionBasis> basisBySession,
                                    List<Item> tradeItems, long windowStart) {
        Item item = new Item(bill);
        item.matchSource = "POSITION_REPLAY";
        if (bill.instId() == null || bill.instId().isBlank())
            return fundingUnallocated(item, REASON_FUNDING_INSTRUMENT_UNKNOWN);

        boolean external = tradeItems.stream()
                .filter(trade -> bill.instId().equals(trade.bill.instId()))
                .filter(trade -> trade.bill.ts() <= bill.ts())
                .anyMatch(trade -> !KIND_STRATEGY.equals(trade.kind)
                        || !KNOWN_DIRECTIONS.contains(trade.direction)
                        || !KNOWN_EFFECTS.contains(trade.positionEffect));
        if (external) return fundingUnallocated(item, REASON_FUNDING_EXTERNAL);

        List<Instance> eligible = instances.stream()
                .filter(instance -> bill.instId().equals(instance.instId()))
                .filter(instance -> instance.frozenAt() != null
                        && instance.frozenAt().toEpochMilli() <= bill.ts())
                .toList();
        List<Instance> notYetActive = instances.stream()
                .filter(instance -> bill.instId().equals(instance.instId()))
                .filter(instance -> instance.frozenAt() == null
                        || instance.frozenAt().toEpochMilli() > bill.ts())
                .toList();

        List<Instance> active = new ArrayList<>();
        boolean evidenceMissing = false;
        boolean ambiguousPosition = false;
        for (Instance instance : eligible) {
            PositionBasis basis = basisBySession.get(instance.sessionId());
            if (!usableBasis(instance, basis, bill.ts(), windowStart)) {
                evidenceMissing = true;
                continue;
            }
            PositionReplay replay = replay(instance, basis, bill.ts(), tradeItems);
            if (!replay.valid()) {
                evidenceMissing = true;
                continue;
            }
            if (replay.ambiguous()) {
                ambiguousPosition = true;
                continue;
            }
            if (!replay.flat()) active.add(instance);
        }
        if (active.size() > 1) return fundingUnallocated(item, REASON_FUNDING_MULTIPLE);
        if (evidenceMissing) return fundingUnallocated(item, REASON_FUNDING_POSITION_EVIDENCE_MISSING);
        if (ambiguousPosition) return fundingUnallocated(item, REASON_FUNDING_POSITION_AMBIGUOUS);
        if (active.isEmpty()) {
            if (eligible.isEmpty() && !notYetActive.isEmpty())
                return fundingUnallocated(item, REASON_FUNDING_VERSION_NOT_ACTIVE);
            return fundingUnallocated(item, REASON_FUNDING_NO_POSITION);
        }
        Instance owner = active.getFirst();
        PositionBasis basis = basisBySession.get(owner.sessionId());
        PositionReplay replay = replay(owner, basis, bill.ts(), tradeItems);
        BigDecimal position = replay.longPosition().signum() > 0
                ? replay.longPosition() : replay.shortPosition().negate();
        item.kind = KIND_STRATEGY;
        item.reason = REASON_FUNDING_UNIQUE;
        item.sessionId = owner.sessionId();
        item.versionId = owner.versionId();
        item.strategyName = owner.strategyName();
        item.templateId = owner.templateId();
        item.bar = owner.bar();
        item.instance = owner;
        item.direction = position.signum() > 0 ? "LONG" : "SHORT";
        item.positionAtFunding = position;
        item.positionEvidenceAt = basis.at().toString();
        item.positionEvidenceSource = basis.source();
        return item;
    }

    private static boolean usableBasis(Instance instance, PositionBasis basis, long fundingTs, long windowStart) {
        return basis != null && basis.verified() && basis.at() != null
                && basis.openingLong() != null && basis.openingShort() != null
                && basis.openingLong().signum() >= 0 && basis.openingShort().signum() >= 0
                && basis.at().toEpochMilli() >= windowStart && basis.at().toEpochMilli() <= fundingTs
                && (instance.frozenAt() == null || !basis.at().isBefore(instance.frozenAt()));
    }

    private static PositionReplay replay(Instance instance, PositionBasis basis, long fundingTs,
                                         List<Item> tradeItems) {
        BigDecimal longPosition = basis.openingLong();
        BigDecimal shortPosition = basis.openingShort();
        List<Item> events = tradeItems.stream()
                .filter(trade -> instance.sessionId().equals(trade.sessionId))
                .filter(trade -> trade.bill.ts() <= fundingTs)
                .sorted(Comparator.comparingLong((Item trade) -> trade.bill.ts())
                        .thenComparing(trade -> trade.bill.billId()))
                .toList();
        for (Item event : events) {
            if (event.bill.ts() < basis.at().toEpochMilli() || !KIND_STRATEGY.equals(event.kind)
                    || event.volume == null || event.volume.signum() <= 0
                    || !KNOWN_DIRECTIONS.contains(event.direction) || !KNOWN_EFFECTS.contains(event.positionEffect))
                return new PositionReplay(BigDecimal.ZERO, BigDecimal.ZERO, false);
            if ("OPEN".equals(event.positionEffect)) {
                if ("LONG".equals(event.direction)) longPosition = longPosition.add(event.volume);
                else shortPosition = shortPosition.add(event.volume);
            } else if ("LONG".equals(event.direction)) {
                if (longPosition.compareTo(event.volume) < 0)
                    return new PositionReplay(BigDecimal.ZERO, BigDecimal.ZERO, false);
                longPosition = longPosition.subtract(event.volume);
            } else {
                if (shortPosition.compareTo(event.volume) < 0)
                    return new PositionReplay(BigDecimal.ZERO, BigDecimal.ZERO, false);
                shortPosition = shortPosition.subtract(event.volume);
            }
        }
        return new PositionReplay(longPosition, shortPosition, true);
    }

    private static Item fundingUnallocated(Item item, String reason) {
        item.kind = KIND_FUNDING_UNALLOCATED;
        item.reason = reason;
        item.direction = "UNATTRIBUTED";
        return item;
    }

    private static TradeSemantics semantics(BillRow bill, JsonNode fill) {
        String subtype = bill.subType() == null ? "" : bill.subType().trim();
        String side = switch (subtype) {
            case "3", "6" -> "BUY";
            case "4", "5" -> "SELL";
            default -> fillSide(fill);
        };
        String direction = switch (subtype) {
            case "3", "5" -> "LONG";
            case "4", "6" -> "SHORT";
            default -> fillPositionDirection(fill);
        };
        String effect = switch (subtype) {
            case "3", "4" -> "OPEN";
            case "5", "6" -> "CLOSE";
            default -> fillPositionEffect(fill);
        };
        return new TradeSemantics(side, direction, effect);
    }

    private static String fillSide(JsonNode fill) {
        String explicit = fill.path("side").asText("");
        if ("BUY".equals(explicit) || "SELL".equals(explicit)) return explicit;
        String direction = fill.path("direction").asText("");
        if ("LONG".equals(direction)) return "BUY";
        if ("SHORT".equals(direction)) return "SELL";
        return "UNKNOWN";
    }

    private static String fillPositionDirection(JsonNode fill) {
        String raw = fill.path("positionSide").asText("");
        if (raw.isBlank()) raw = fill.path("posSide").asText("");
        if ("long".equalsIgnoreCase(raw)) return "LONG";
        if ("short".equalsIgnoreCase(raw)) return "SHORT";
        return "UNKNOWN";
    }

    private static String fillPositionEffect(JsonNode fill) {
        String raw = fill.path("positionEffect").asText("");
        if (raw.isBlank()) raw = fill.path("offset").asText("");
        if ("OPEN".equalsIgnoreCase(raw)) return "OPEN";
        if ("CLOSE".equalsIgnoreCase(raw)) return "CLOSE";
        return "UNKNOWN";
    }

    private static Item unmatched(Item item, String reason) {
        item.kind = KIND_UNMATCHED;
        item.reason = reason;
        item.direction = "UNATTRIBUTED";
        return item;
    }

    private static ObjectNode dimensions(ObjectMapper mapper, List<Item> items, BigDecimal accountNet) {
        ObjectNode dimensions = mapper.createObjectNode();
        dimensions.set("market", dimension(mapper, "MARKET", items, accountNet, item -> {
            String key = item.bill.instId().isBlank() ? "UNKNOWN" : item.bill.instId();
            return new Bucket(key, key, item.bill.instId(), item.direction, item, null,
                    KIND_STRATEGY.equals(item.kind));
        }));
        dimensions.set("direction", dimension(mapper, "DIRECTION", items, accountNet, item -> {
            String key = item.direction == null ? "UNATTRIBUTED" : item.direction;
            return new Bucket(key, directionLabel(key), item.bill.instId(), key, item, null,
                    KIND_STRATEGY.equals(item.kind));
        }));
        dimensions.set("strategy", dimension(mapper, "STRATEGY", items, accountNet, item -> {
            if (KIND_STRATEGY.equals(item.kind))
                return new Bucket(item.versionId, item.strategyName, item.bill.instId(), item.direction,
                        item, item.instance, true);
            String key = item.kind;
            return new Bucket(key, strategyLabel(key), item.bill.instId(), item.direction, item, null, false);
        }));
        return dimensions;
    }

    private record Bucket(String key, String label, String instId, String direction, Item item, Instance instance,
                          boolean attributed) { }

    private static ObjectNode dimension(ObjectMapper mapper, String name, List<Item> items, BigDecimal accountNet,
                                        java.util.function.Function<Item, Bucket> bucketing) {
        Map<String, Group> groups = new LinkedHashMap<>();
        for (Item item : items) {
            Bucket bucket = bucketing.apply(item);
            Group group = groups.computeIfAbsent(bucket.key(), ignored -> new Group(bucket.key(), bucket.label(),
                    bucket.instId(), bucket.direction(), bucket.instance()));
            group.add(item);
        }
        BigDecimal attributed = BigDecimal.ZERO, unattributed = BigDecimal.ZERO;
        ArrayNode rows = mapper.createArrayNode();
        for (Group group : groups.values()) {
            boolean isAttributed = group.fullyAttributed();
            if (isAttributed) attributed = attributed.add(group.net());
            else unattributed = unattributed.add(group.net());
            ObjectNode row = rows.addObject().put("key", group.key).put("label", group.label)
                    .put("kind", group.kind()).put("instId", group.instId).put("direction", group.direction)
                    .put("billCount", group.count).put("grossRealizedPnl", group.gross)
                    .put("tradingFees", group.fees).put("fundingPnl", group.funding)
                    .put("netRealizedPnl", group.net()).put("attributed", isAttributed);
            nullable(row, "sessionId", group.sessionId);
            nullable(row, "strategyVersionId", group.versionId);
            nullable(row, "strategyName", group.strategyName);
            nullable(row, "templateId", group.templateId);
            nullable(row, "bar", group.bar);
            nullable(row, "parametersDigest", group.parametersDigest);
            nullable(row, "frozenAt", group.frozenAt == null ? null : group.frozenAt.toString());
        }
        ObjectNode result = mapper.createObjectNode().put("dimension", name)
                .put("attributedNet", attributed).put("unattributedNet", unattributed)
                .put("totalNet", attributed.add(unattributed))
                .put("difference", attributed.add(unattributed).subtract(accountNet))
                .put("reconciles", attributed.add(unattributed).compareTo(accountNet) == 0);
        result.set("rows", rows);
        return result;
    }

    private static final class Group {
        final String key, label, instId, direction;
        final Instance instance;
        BigDecimal gross = BigDecimal.ZERO, fees = BigDecimal.ZERO, funding = BigDecimal.ZERO;
        int count, strategyCount, manualCount, unmatchedCount, fundingUnallocatedCount;
        String sessionId, versionId, strategyName, templateId, bar, parametersDigest;
        Instant frozenAt;

        Group(String key, String label, String instId, String direction, Instance instance) {
            this.key = key;
            this.label = label;
            this.instId = instId;
            this.direction = direction;
            this.instance = instance;
        }

        void add(Item item) {
            if (item.bill.funding()) funding = funding.add(item.bill.pnl());
            else gross = gross.add(item.bill.pnl());
            fees = fees.add(item.bill.fee());
            count++;
            switch (item.kind) {
                case KIND_STRATEGY -> {
                    strategyCount++;
                    sessionId = item.sessionId;
                    versionId = item.versionId;
                    strategyName = item.strategyName;
                    templateId = item.templateId;
                    bar = item.bar;
                    if (item.instance != null) {
                        parametersDigest = item.instance.parametersDigest();
                        frozenAt = item.instance.frozenAt();
                    }
                }
                case KIND_MANUAL -> manualCount++;
                case KIND_FUNDING_UNALLOCATED -> fundingUnallocatedCount++;
                default -> unmatchedCount++;
            }
        }

        boolean fullyAttributed() {
            return strategyCount > 0 && manualCount == 0 && unmatchedCount == 0 && fundingUnallocatedCount == 0;
        }

        String kind() {
            if (fullyAttributed()) return KIND_STRATEGY;
            if (manualCount > 0) return KIND_MANUAL;
            if (unmatchedCount > 0) return KIND_UNMATCHED;
            if (fundingUnallocatedCount > 0) return KIND_FUNDING_UNALLOCATED;
            return KIND_UNMATCHED;
        }

        BigDecimal net() {
            return gross.add(fees).add(funding);
        }
    }

    private static String directionLabel(String key) {
        return switch (key) {
            case "LONG" -> "多头持仓";
            case "SHORT" -> "空头持仓";
            default -> "无方向或未归属";
        };
    }

    private static String strategyLabel(String kind) {
        return switch (kind) {
            case KIND_MANUAL -> "人工交易";
            case KIND_UNMATCHED -> "未唯一匹配";
            case KIND_FUNDING_UNALLOCATED -> "无法拆分的资金费";
            default -> kind;
        };
    }

    private static ArrayNode itemsArray(ObjectMapper mapper, List<Item> items) {
        ArrayNode array = mapper.createArrayNode();
        for (Item item : items) {
            ObjectNode row = array.addObject().put("billId", item.bill.billId())
                    .put("ts", item.bill.ts()).put("instId", item.bill.instId())
                    .put("subType", item.bill.subType()).put("trade", item.bill.trade())
                    .put("funding", item.bill.funding()).put("pnl", item.bill.pnl())
                    .put("fee", item.bill.fee()).put("net", item.net())
                    .put("balanceChange", item.bill.balanceChange())
                    .put("attributionKind", item.kind).put("reason", item.reason)
                    .put("matchSource", item.matchSource);
            nullable(row, "sessionId", item.sessionId);
            nullable(row, "strategyVersionId", item.versionId);
            nullable(row, "strategyName", item.strategyName);
            nullable(row, "templateId", item.templateId);
            nullable(row, "bar", item.bar);
            nullable(row, "direction", item.direction);
            nullable(row, "side", item.side);
            nullable(row, "positionEffect", item.positionEffect);
            nullable(row, "orderId", item.orderId);
            nullable(row, "clientOrderId", item.clientOrderId);
            nullable(row, "fillId", item.fillId);
            if (item.price == null) row.putNull("price"); else row.put("price", item.price);
            if (item.volume == null) row.putNull("volume"); else row.put("volume", item.volume);
            if (item.positionAtFunding == null) row.putNull("positionAtFunding");
            else row.put("positionAtFunding", item.positionAtFunding);
            nullable(row, "positionEvidenceAt", item.positionEvidenceAt);
            nullable(row, "positionEvidenceSource", item.positionEvidenceSource);
        }
        return array;
    }

    private static ArrayNode reasons(ObjectMapper mapper, List<Item> items) {
        Map<String, Totals> totals = new LinkedHashMap<>();
        for (Item item : items) {
            Totals total = totals.computeIfAbsent(item.reason, ignored -> new Totals(item.reason,
                    REASON_LABELS.getOrDefault(item.reason, item.reason), item.kind, item.bill.instId(),
                    item.direction, item.sessionId, item.versionId, item.strategyName, item.templateId,
                    item.bar, null, null, KIND_STRATEGY.equals(item.kind)));
            total.add(item.bill.pnl(), item.bill.fee(), item.bill.funding());
        }
        ArrayNode array = mapper.createArrayNode();
        totals.values().forEach(total -> array.addObject().put("code", total.key).put("label", total.label)
                .put("kind", total.kind).put("billCount", total.count).put("netRealizedPnl", total.net()));
        return array;
    }

    private static ArrayNode versions(ObjectMapper mapper, List<Item> items, Map<String, Instance> instances) {
        Set<String> seen = new HashSet<>();
        ArrayNode array = mapper.createArrayNode();
        for (Item item : items) {
            if (!KIND_STRATEGY.equals(item.kind) || item.versionId == null
                    || !seen.add(item.sessionId + "|" + item.versionId)) continue;
            Instance instance = instances.get(item.sessionId);
            if (instance == null) continue;
            array.addObject().put("versionId", instance.versionId()).put("sessionId", instance.sessionId())
                    .put("strategyName", instance.strategyName()).put("templateId", instance.templateId())
                    .put("instId", instance.instId()).put("bar", instance.bar())
                    .put("parametersDigest", instance.parametersDigest())
                    .put("frozenAt", instance.frozenAt().toString()).put("snapshotSource", "SESSION_PARAMETERS");
        }
        return array;
    }

    private static void nullable(ObjectNode node, String key, String value) {
        if (value == null || value.isBlank()) node.putNull(key); else node.put(key, value);
    }

    private static BigDecimal decimal(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) return null;
        try {
            return value.isNumber() ? value.decimalValue() : new BigDecimal(value.asText());
        } catch (RuntimeException exception) {
            return null;
        }
    }

    static String digest(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return "sha256:" + java.util.HexFormat.of().formatHex(bytes);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    static String parametersDigest(JsonNode parameters, ObjectMapper mapper) {
        return digest(mapper.valueToTree(parameters).toString());
    }

    static String versionId(String templateId, String strategyName, String instId, String bar,
                            String parametersDigest) {
        return digest(String.join("\u001f", "V1", templateId, strategyName, instId, bar, parametersDigest));
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("盈利来源归因数据不完整或冲突。");
    }
}
