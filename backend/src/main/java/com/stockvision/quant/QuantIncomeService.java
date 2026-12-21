package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

/** Actual signed bill PnL and fees. Never deduct these again from exchange equity. */
@Service
public class QuantIncomeService {
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final List<String> BILL_DIGEST_FIELDS = List.of(
            "ts", "type", "subType", "ccy", "instType", "ctType", "instId", "mgnMode",
            "ordId", "pnl", "fee", "balChg", "bal", "sz", "px");
    private static final List<String> FILL_DIGEST_FIELDS = List.of(
            "billId", "tradeId", "exchangeTradeId", "orderId", "clientOrderId", "instId",
            "direction", "price", "volume", "fee", "feeCcy", "realizedPnl", "datetime", "exchangeTs");
    private static final BigDecimal TWO = new BigDecimal("2");
    private static final BigDecimal TEN_THOUSAND = new BigDecimal("10000");
    private static final int MAX_COST_ITEMS = 50;
    private static final int MAX_FILL_PAGES = 50;
    private static final long FILL_SCAN_BUDGET_NANOS = Duration.ofSeconds(22).toNanos();
    private static final long MAX_ESTIMATE_QUOTE_AGE_MILLIS = 65_000;
    private static final Set<String> IMMEDIATE_POLICIES = Set.of("FOK_ENTRY", "IOC_EXIT");

    /** Exchange reads only. The execution state endpoint can reconcile and write fills. */
    public JsonNode overview() {
        long revision = gateway.accountRevision();
        JsonNode snapshot = gateway.state();
        if (revision != gateway.accountRevision()) throw invalid();
        var result = mapper.createObjectNode().put("environment",environment.name()).put("at",clock.millis());
        result.set("connection", snapshot.path("connection"));
        if (!snapshot.path("connection").path("connected").asBoolean()) return result;
        if (!environment.name().equals(snapshot.path("connection").path("environment").asText())
                || !snapshot.path("positions").isArray() || !snapshot.path("orders").isArray()) throw invalid();
        result.set("account", snapshot.path("account"));
        result.set("positions", snapshot.path("positions"));
        var pending = result.putArray("pending");
        for (var order : snapshot.path("orders")) {
            if (Set.of("NOTTRADED","PARTTRADED","NEEDS_RECONCILIATION").contains(order.path("status").asText())) pending.add(order);
        }
        result.put("needsReconciliationCount", (int) java.util.stream.StreamSupport.stream(snapshot.path("orders").spliterator(), false)
                .filter(order -> "NEEDS_RECONCILIATION".equals(order.path("status").asText())).count());
        result.put("possiblyTruncated", snapshot.path("possiblyTruncated").asBoolean(pending.size() >= snapshot.path("snapshotLimit").asInt(100)));
        result.put("pendingLimitReached", snapshot.path("pendingLimitReached").asBoolean(false));
        result.put("historyLimitReached", snapshot.path("historyLimitReached").asBoolean(false));
        result.put("truncationNote", snapshot.path("snapshotNote").asText(""));
        return result;
    }

    private static final class Totals {
        BigDecimal gross = BigDecimal.ZERO, fees = BigDecimal.ZERO, funding = BigDecimal.ZERO;
        int count, tradeCount, fundingCount;
        void add(boolean isFunding, BigDecimal pnl, BigDecimal fee) {
            if (isFunding) {
                funding = funding.add(pnl);
                fundingCount++;
            } else {
                gross = gross.add(pnl);
                tradeCount++;
            }
            fees = fees.add(fee);
            count++;
        }
        BigDecimal net() { return gross.add(fees).add(funding); }
        void write(ObjectNode node) {
            node.put("grossRealizedPnl",gross).put("tradingFees",fees).put("fundingPnl",funding)
                .put("netRealizedPnl",net()).put("billCount",count);
        }
    }

    private static final class Transfers {
        BigDecimal in = BigDecimal.ZERO, out = BigDecimal.ZERO;
        int inCount, outCount;
        void add(boolean incoming, BigDecimal amount) {
            if (incoming) {
                in = in.add(amount);
                inCount++;
            } else {
                out = out.add(amount);
                outCount++;
            }
        }
        int count() { return inCount + outCount; }
        BigDecimal net() { return in.add(out); }
        void write(ObjectNode node) {
            node.put("currency","USDT").put("transferIn",in).put("transferOut",out)
                    .put("netExternalFlow",net()).put("billCount",count())
                    .put("transferInCount",inCount).put("transferOutCount",outCount);
        }
        void writeUnavailable(ObjectNode node) {
            node.put("currency","USDT").putNull("transferIn").putNull("transferOut")
                    .putNull("netExternalFlow").put("billCount",count())
                    .put("transferInCount",inCount).put("transferOutCount",outCount);
        }
    }

    private static final class Ledger {
        final long begin, end;
        final LocalDate firstDay, lastDay;
        final HashMap<String, JsonNode> seen = new HashMap<>();
        final TreeMap<String, JsonNode> unique = new TreeMap<>();
        final TreeMap<LocalDate, TreeMap<String, Totals>> days = new TreeMap<>();
        final Totals total = new Totals();
        final Transfers transfers = new Transfers();
        final List<QuantStrategyIncome.Bill> bills = new ArrayList<>();
        final List<JsonNode> incomeBillRows = new ArrayList<>();
        final List<TradeBill> tradeBills = new ArrayList<>();
        int duplicateCount, unclassifiedCount, rowBalanceDifferenceCount;
        BigDecimal balanceChange = BigDecimal.ZERO;
        boolean balanceKnown = true;

        Ledger(long begin, long end) {
            this.begin = begin;
            this.end = end;
            firstDay = Instant.ofEpochMilli(begin).atZone(BEIJING).toLocalDate();
            lastDay = Instant.ofEpochMilli(end).atZone(BEIJING).toLocalDate();
            firstDay.datesUntil(lastDay.plusDays(1)).forEach(date -> days.put(date,new TreeMap<>()));
        }

        void add(JsonNode row, boolean transferFeed) {
            String id = row.path("billId").asText();
            if (!id.matches("[0-9]{1,40}")) throw invalid();
            JsonNode previous = seen.putIfAbsent(id,row);
            if (previous != null) {
                if (!previous.equals(row)) throw invalid();
                duplicateCount++;
                return;
            }
            long ts;
            try { ts = Long.parseLong(row.path("ts").asText()); }
            catch (RuntimeException exception) { throw invalid(); }
            if (ts < begin || ts > end) return;
            if (!"USDT".equals(row.path("ccy").asText())) throw invalid();
            String type = row.path("type").asText();
            if (transferFeed && !"1".equals(type)) throw invalid();
            if (!transferFeed && !"1".equals(type) && !"SWAP".equals(row.path("instType").asText())) throw invalid();
            unique.put(id,row);
            String subType = row.path("subType").asText();
            if ("1".equals(type)) addTransfer(row,subType);
            else if ("2".equals(type)) addIncome(row,false,ts);
            else if ("8".equals(type) || Set.of("173","174").contains(subType)) addIncome(row,true,ts);
            else addUnclassified(row);
        }

        private void addTransfer(JsonNode row, String subType) {
            if (!Set.of("11","12").contains(subType)) {
                addUnclassified(row);
                return;
            }
            BigDecimal amount = number(row,"balChg",true);
            number(row,"pnl",false);
            number(row,"fee",false);
            boolean incoming = "11".equals(subType);
            if ((incoming && amount.signum() <= 0) || (!incoming && amount.signum() >= 0)) throw invalid();
            transfers.add(incoming,amount);
            balanceChange = balanceChange.add(amount);
        }

        private void addIncome(JsonNode row, boolean isFunding, long ts) {
            BigDecimal pnl = number(row,"pnl",true);
            BigDecimal fee = number(row,"fee",!isFunding);
            BigDecimal change = number(row,"balChg",true);
            if (change.compareTo(pnl.add(fee)) != 0) rowBalanceDifferenceCount++;
            balanceChange = balanceChange.add(change);
            total.add(isFunding,pnl,fee);
            String symbol = row.path("instId").asText("");
            incomeBillRows.add(row);
            bills.add(new QuantStrategyIncome.Bill(row.path("billId").asText(), ts, symbol,
                    row.path("ordId").asText(), row.path("clOrdId").asText(""), row.path("mgnMode").asText(),
                    row.path("subType").asText(), "2".equals(row.path("type").asText()), isFunding, pnl, fee, change,
                    optionalNumber(row,"px"), optionalNumber(row,"sz")));
            if (!isFunding) tradeBills.add(new TradeBill(row.path("billId").asText(), ts, symbol,
                    row.path("ordId").asText(), row.path("subType").asText(), pnl, fee, change,
                    optionalNumber(row,"px"), optionalNumber(row,"sz")));
            days.get(Instant.ofEpochMilli(ts).atZone(BEIJING).toLocalDate())
                    .computeIfAbsent(symbol.isBlank() ? "未归属" : symbol, key -> new Totals())
                    .add(isFunding,pnl,fee);
        }

        private void addUnclassified(JsonNode row) {
            unclassifiedCount++;
            BigDecimal change = optionalNumber(row,"balChg");
            if (change == null) balanceKnown = false;
            else balanceChange = balanceChange.add(change);
        }
    }
    private record TradeBill(String billId, long ts, String instId, String orderId, String subType,
                             BigDecimal pnl, BigDecimal fee, BigDecimal balanceChange,
                             BigDecimal price, BigDecimal size) { }

    private static final class FillScan {
        boolean complete;
        int duplicateCount;
        final HashMap<String, JsonNode> seen = new HashMap<>();
        final TreeMap<String, JsonNode> unique = new TreeMap<>();
        final List<JsonNode> fills = new ArrayList<>();
    }

    private static final class IntentIndex {
        final Map<String, JsonNode> byOrder = new HashMap<>();
        final Map<String, JsonNode> byClient = new HashMap<>();
        final Set<String> ambiguousOrders = new HashSet<>();
        final Set<String> ambiguousClients = new HashSet<>();

        void add(String orderId, String clientId, JsonNode intent) {
            remember(byOrder, ambiguousOrders, orderId, intent);
            remember(byClient, ambiguousClients, clientId, intent);
        }

        JsonNode find(JsonNode fill) {
            String order = fill.path("orderId").asText("");
            String client = fill.path("clientOrderId").asText("");
            JsonNode byOrderMatch = !order.isBlank() && !ambiguousOrders.contains(order)
                    ? byOrder.get(order) : null;
            JsonNode byClientMatch = !client.isBlank() && !ambiguousClients.contains(client)
                    ? byClient.get(client) : null;
            if (byOrderMatch != null && byClientMatch != null && !byOrderMatch.equals(byClientMatch)) return null;
            JsonNode match = byOrderMatch != null ? byOrderMatch : byClientMatch;
            if (match == null) return null;
            String intentClient = match.path("clientOrderId").asText("");
            if (!client.isBlank() && !intentClient.isBlank() && !client.equals(intentClient)) return null;
            return match;
        }

        private static void remember(Map<String, JsonNode> values, Set<String> ambiguous,
                                     String key, JsonNode intent) {
            if (key == null || key.isBlank()) return;
            JsonNode previous = values.putIfAbsent(key, intent);
            if (previous != null && !previous.equals(intent)) ambiguous.add(key);
        }
    }

    private record FillMatch(JsonNode fill, String unavailableReason) { }

    private static final class FillAllocation {
        final Map<String, FillMatch> byBill = new HashMap<>();
        final Set<String> used = new HashSet<>();

        boolean claim(JsonNode fill) {
            String tradeId = fill.path("tradeId").asText("");
            return !tradeId.isBlank() && used.add(tradeId);
        }
    }
    private static final int MAX_BILL_PAGES = 50;
    private static final long BILL_SCAN_BUDGET_NANOS = Duration.ofSeconds(22).toNanos();
    private final OkxTradingGateway gateway;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final QuantLiveRepository repository;
    private final OkxTradingEnvironment environment;
    private ObjectNode cached;
    private long cachedRevision;
    private List<QuantStrategyIncome.Bill> cachedBills = List.of();
    private List<JsonNode> cachedBillRows = List.of();
    private List<TradeBill> cachedTradeBills = List.of();
    @org.springframework.beans.factory.annotation.Autowired
    QuantIncomeService(OKXDemoGateway gateway,ObjectMapper mapper,@Qualifier("quantLiveRepository") QuantLiveRepository repository) {
        this(gateway,mapper,Clock.systemUTC(),repository,OkxTradingEnvironment.DEMO);
    }
    QuantIncomeService(OKXDemoGateway gateway,ObjectMapper mapper,Clock clock) { this(gateway,mapper,clock,null,OkxTradingEnvironment.DEMO); }
    QuantIncomeService(OkxTradingGateway gateway,ObjectMapper mapper,Clock clock,QuantLiveRepository repository,
                       OkxTradingEnvironment environment) {
        this.gateway=gateway;this.mapper=mapper;this.clock=clock;this.repository=repository;this.environment=environment;
    }

    public synchronized JsonNode income() {
        long end=clock.millis();
        long revision = gateway.accountRevision();
        if(cached!=null && cachedRevision == revision && end>=cached.path("asOfMillis").asLong() && end-cached.path("asOfMillis").asLong()<60_000) return cached.deepCopy();
        long begin=end-Duration.ofDays(7).toMillis();
        var ledger = new Ledger(begin,end);
        boolean incomeScanComplete = false, transferScanComplete = false;
        int pages = 0;
        long scanStarted = System.nanoTime();
        String cursor = null;
        while (pages < MAX_BILL_PAGES && System.nanoTime() - scanStarted < BILL_SCAN_BUDGET_NANOS) {
            pages++;
            JsonNode rows = gateway.incomeBills(begin,end,cursor);
            requirePage(rows);
            for (JsonNode row : rows) ledger.add(row,false);
            if (rows.size() < 100) {
                incomeScanComplete = true;
                break;
            }
            String next = rows.get(rows.size()-1).path("billId").asText();
            if (next.equals(cursor)) throw invalid();
            cursor = next;
        }
        cursor = null;
        while (pages < MAX_BILL_PAGES && System.nanoTime() - scanStarted < BILL_SCAN_BUDGET_NANOS) {
            pages++;
            JsonNode rows = gateway.transferBills(begin,end,cursor);
            requirePage(rows);
            for (JsonNode row : rows) ledger.add(row,true);
            if (rows.size() < 100) {
                transferScanComplete = true;
                break;
            }
            String next = rows.get(rows.size()-1).path("billId").asText();
            if (next.equals(cursor)) throw invalid();
            cursor = next;
        }
        boolean scanned = incomeScanComplete && transferScanComplete;
        BigDecimal computed = ledger.total.gross.add(ledger.total.fees).add(ledger.total.funding);
        BigDecimal reported = ledger.total.net();
        BigDecimal difference = reported.subtract(computed);
        BigDecimal externalFlow = ledger.transfers.net();
        BigDecimal unexplained = ledger.balanceKnown
                ? ledger.balanceChange.subtract(reported).subtract(externalFlow) : null;
        boolean balanceReconciled = scanned && unexplained != null && unexplained.signum() == 0
                && ledger.rowBalanceDifferenceCount == 0;
        boolean reconciled = balanceReconciled && difference.signum() == 0 && ledger.unclassifiedCount == 0;
        ObjectNode result=mapper.createObjectNode().put("currency","USDT").put("scope","ACCOUNT_LINEAR_SWAP_7D")
                .put("environment",environment.name())
                .put("from",java.time.Instant.ofEpochMilli(begin).toString()).put("asOf",java.time.Instant.ofEpochMilli(end).toString())
                .put("asOfMillis",end).put("complete",reconciled).put("billCount",ledger.total.count)
                .put("incomeBillCount",ledger.total.count).put("transferBillCount",ledger.transfers.count())
                .put("totalBillCount",ledger.unique.size()).put("duplicateIgnoredCount",ledger.duplicateCount)
                .put("unclassifiedBillCount",ledger.unclassifiedCount);
        ObjectNode transfers = result.putObject("transfers");
        ObjectNode reconciliation = result.putObject("reconciliation")
                .put("complete",reconciled).put("formula","grossRealizedPnl + tradingFees + fundingPnl = netRealizedPnl")
                .put("balanceFormula","reportedBalanceChange = netRealizedPnl + netExternalFlow + unexplainedBalanceChange")
                .put("incomeScanComplete",incomeScanComplete).put("transferScanComplete",transferScanComplete)
                .put("balanceComplete",ledger.balanceKnown).put("balanceReconciled",balanceReconciled)
                .put("tradeBillCount",ledger.total.tradeCount).put("fundingBillCount",ledger.total.fundingCount)
                .put("transferInCount",ledger.transfers.inCount).put("transferOutCount",ledger.transfers.outCount)
                .put("unclassifiedBillCount",ledger.unclassifiedCount).put("uniqueBillCount",ledger.unique.size())
                .put("duplicateIgnoredCount",ledger.duplicateCount)
                .put("rowBalanceDifferenceCount",ledger.rowBalanceDifferenceCount);
        if (scanned) {
            reconciliation.put("computedNetRealizedPnl",computed).put("reportedNetRealizedPnl",reported)
                    .put("difference",difference).put("netExternalFlow",externalFlow);
            if (ledger.balanceKnown) reconciliation.put("reportedBalanceChange",ledger.balanceChange)
                    .put("unexplainedBalanceChange",unexplained);
            else reconciliation.putNull("reportedBalanceChange").putNull("unexplainedBalanceChange");
            reconciliation.put("billSetDigest",billSetDigest(ledger.unique));
        } else {
            reconciliation.putNull("computedNetRealizedPnl").putNull("reportedNetRealizedPnl")
                    .putNull("difference").putNull("netExternalFlow").putNull("reportedBalanceChange")
                    .putNull("unexplainedBalanceChange").putNull("billSetDigest");
        }
        if (reconciled) {
            ledger.total.write(result);
            ledger.transfers.write(transfers);
            var calendar = result.putArray("calendar");
            ledger.days.forEach((date, instruments) -> {
                var day = calendar.addObject().put("date",date.toString())
                        .put("partial",date.equals(ledger.firstDay) || date.equals(ledger.lastDay));
                var byMarket = day.putArray("markets");
                BigDecimal net = BigDecimal.ZERO;
                for (var market : instruments.entrySet()) {
                    var item = byMarket.addObject().put("instId",market.getKey());
                    market.getValue().write(item);
                    net = net.add(item.path("netRealizedPnl").decimalValue());
                }
                day.put("netRealizedPnl",net);
            });
        }
        else {
            result.putNull("netRealizedPnl").putNull("grossRealizedPnl").putNull("tradingFees").putNull("fundingPnl");
            ledger.transfers.writeUnavailable(transfers);
        }
        String message;
        if (!scanned) message = "近7天账单未读完，已读取 "+ledger.unique.size()+" 笔，净收益与转入转出待核对。";
        else if (ledger.unclassifiedCount > 0) message = "近7天账单含 "+ledger.unclassifiedCount+" 笔未分类记录，净收益与转入转出待核对。";
        else if (difference.signum() != 0 || unexplained == null || unexplained.signum() != 0
                || ledger.rowBalanceDifferenceCount != 0)
            message = "近7天账单余额变化未能逐笔对平，净收益与转入转出待核对。";
        else message = "账户近7天USDT线性永续已实现净收益，含带符号手续费与资金费；转入转出按账户USDT划转单列，不计入已实现净收益，也不含浮动盈亏。";
        result.put("message",message);
        if (revision != gateway.accountRevision()) throw invalid();
        cachedRevision = revision;
        cachedBills=List.copyOf(ledger.bills);
        cachedBillRows=List.copyOf(ledger.incomeBillRows);
        cachedTradeBills=List.copyOf(ledger.tradeBills);
        cached=result;
        return result.deepCopy();
    }

    public synchronized JsonNode costAnalysis() {
        long revision = gateway.accountRevision();
        ObjectNode account = (ObjectNode) income();
        if (revision != gateway.accountRevision()) throw invalid();
        if (!account.path("complete").asBoolean(false))
            return costUnavailable(account,"收益账单未完整读取，交易成本暂不复算。",null);
        long begin = Instant.parse(account.path("from").asText()).toEpochMilli();
        long end = account.path("asOfMillis").asLong();
        FillScan scan = scanFills(begin,end);
        if (!scan.complete)
            return costUnavailable(account,"近7天成交历史未读完，交易成本暂不复算。",scan);
        IntentIndex intents = intentIndex();
        Map<String,JsonNode> fillsByBill = new HashMap<>();
        Map<String,List<JsonNode>> fillsByOrder = new HashMap<>();
        for (JsonNode fill : scan.fills) {
            String billId = fill.path("billId").asText("");
            if (!billId.isBlank()) fillsByBill.put(billId,fill);
            String orderId = fill.path("orderId").asText("");
            if (!orderId.isBlank()) fillsByOrder.computeIfAbsent(orderId,ignored -> new ArrayList<>()).add(fill);
        }
        List<TradeBill> ordered = new ArrayList<>(cachedTradeBills);
        ordered.sort(Comparator.comparingLong(TradeBill::ts).reversed()
                .thenComparing(TradeBill::billId,Comparator.reverseOrder()));
        boolean truncated = ordered.size() > MAX_COST_ITEMS;
        if (truncated) ordered = ordered.subList(0,MAX_COST_ITEMS);
        Map<String,JsonNode> specifications = new HashMap<>();
        ArrayNode items = mapper.createArrayNode();
        int matched = 0, estimated = 0;
        FillAllocation allocation = allocateFills(ordered,fillsByBill,fillsByOrder);
        for (TradeBill bill : ordered) {
            FillMatch match = allocation.byBill.get(bill.billId());
            JsonNode fill = match == null ? null : match.fill();
            String unavailableReason = match == null ? null : match.unavailableReason();
            ObjectNode item = costItem(bill,fill,intents,specifications,unavailableReason);
            items.add(item);
            if (item.path("reconciliation").path("fillMatched").asBoolean()) matched++;
            if (item.hasNonNull("estimated")) estimated++;
        }
        ObjectNode result = costShell(account,true,scan);
        result.put("tradeBillCount",account.path("reconciliation").path("tradeBillCount").asInt())
                .put("fillCount",scan.fills.size()).put("itemCount",items.size())
                .put("matchedFillCount",matched).put("estimatedCount",estimated).put("truncated",truncated);
        result.set("items",items);
        result.put("message","近7天成交账单已与成交历史核对；实际手续费取 OKX 账单带符号值，价差和滑点仅为到达盘口估算，不再次从实际净额扣除，资金费不分配到单笔成交。");
        if (revision != gateway.accountRevision()) throw invalid();
        return result;
    }

    private ObjectNode costUnavailable(ObjectNode account, String message, FillScan scan) {
        ObjectNode result = costShell(account,false,scan);
        result.put("tradeBillCount",account.path("reconciliation").path("tradeBillCount").asInt())
                .put("fillCount",scan == null ? 0 : scan.fills.size()).put("itemCount",0)
                .put("matchedFillCount",0).put("estimatedCount",0).put("truncated",false);
        result.putArray("items");
        result.put("message",message);
        return result;
    }

    private ObjectNode costShell(ObjectNode account, boolean complete, FillScan scan) {
        ObjectNode result = mapper.createObjectNode().put("environment",environment.name()).put("currency","USDT")
                .put("scope","TRADE_COST_7D").put("from",account.path("from").asText())
                .put("asOf",account.path("asOf").asText()).put("asOfMillis",account.path("asOfMillis").asLong())
                .put("complete",complete).put("costTreatment","BILL_ACTUAL_PLUS_ANALYSIS_ONLY_ESTIMATE")
                .put("fundingTreatment","ACCOUNT_FUNDING_NOT_ALLOCATED_TO_FILL")
                .put("fillScanComplete",scan != null && scan.complete)
                .put("fillDuplicateIgnoredCount",scan == null ? 0 : scan.duplicateCount);
        result.putObject("estimatePolicy")
                .put("source","PERSISTED_ORDER_INTENT_ARRIVAL_BOOK")
                .put("maxQuoteAgeMillis",MAX_ESTIMATE_QUOTE_AGE_MILLIS)
                .put("passiveOrdersEstimated",false).put("positiveSign","ADVERSE")
                .putArray("immediatePolicies").add("FOK_ENTRY").add("IOC_EXIT");
        JsonNode billDigest = account.path("reconciliation").path("billSetDigest");
        if (billDigest.isTextual()) result.put("billSetDigest",billDigest.asText());
        else result.putNull("billSetDigest");
        if (scan != null && scan.complete) result.put("fillSetDigest",fillSetDigest(scan.unique));
        else result.putNull("fillSetDigest");
        return result;
    }

    private FillScan scanFills(long begin, long end) {
        FillScan scan = new FillScan();
        int pages = 0;
        String cursor = null;
        long started = System.nanoTime();
        while (pages < MAX_FILL_PAGES && System.nanoTime() - started < FILL_SCAN_BUDGET_NANOS) {
            pages++;
            JsonNode rows = gateway.fillHistory(begin,end,cursor);
            requirePage(rows);
            for (JsonNode row : rows) addFill(scan,row,begin,end);
            if (rows.size() < 100) {
                scan.complete = true;
                break;
            }
            String next = rows.get(rows.size()-1).path("billId").asText("");
            if (!next.matches("[0-9]{1,40}") || next.equals(cursor)) throw invalid();
            cursor = next;
        }
        return scan;
    }

    private static void addFill(FillScan scan, JsonNode row, long begin, long end) {
        String billId = row.path("billId").asText("");
        String tradeId = row.path("tradeId").asText("");
        if (!billId.isBlank() && !billId.matches("[0-9]{1,40}")) throw invalid();
        if (tradeId.isBlank()) throw invalid();
        Instant at;
        try {
            at = Instant.parse(row.path("exchangeTs").asText(
                    row.path("datetime").asText()));
        }
        catch (RuntimeException exception) { throw invalid(); }
        if (at.toEpochMilli() < begin || at.toEpochMilli() > end) return;
        if (!row.path("instId").asText("").matches("[A-Z0-9]{1,20}-USDT-SWAP")) return;
        String key = billId.isBlank() ? "trade:" + tradeId : "bill:" + billId;
        JsonNode previous = scan.seen.putIfAbsent(key,row);
        if (previous != null) {
            if (!previous.equals(row)) throw invalid();
            scan.duplicateCount++;
            return;
        }
        scan.unique.put(key,row);
        scan.fills.add(row);
    }

    private IntentIndex intentIndex() {
        IntentIndex index = new IntentIndex();
        if (repository == null) return index;
        for (QuantLiveModels.Session session : repository.incomeSessions()) {
            for (QuantLiveRepository.Owned link : repository.links(session)) {
                if (link.intent() == null) continue;
                String orderId = link.order() == null ? "" : link.order().path("orderId").asText("");
                String clientId = link.clientOrderId();
                if (clientId == null || clientId.isBlank()) clientId = link.intent().path("clientOrderId").asText("");
                index.add(orderId,clientId,link.intent());
            }
        }
        return index;
    }

    private ObjectNode costItem(TradeBill bill, JsonNode fill, IntentIndex intents,
                                 Map<String,JsonNode> specifications, String matchUnavailableReason) {
        ObjectNode item = mapper.createObjectNode().put("billId",bill.billId()).put("billTs",bill.ts())
                .put("instId",bill.instId()).put("orderId",bill.orderId());
        item.putObject("actual").put("realizedPnl",bill.pnl())
                .put("feeSigned",bill.fee()).put("balanceChange",bill.balanceChange())
                .put("netAfterFee",bill.pnl().add(bill.fee()));
        ObjectNode reconciliation = item.putObject("reconciliation").put("fillMatched",fill != null);
        if (fill == null) {
            item.putNull("clientOrderId").putNull("exchangeTradeId").putNull("fillId")
                    .put("positionEffect",positionEffect(bill.subType(),null))
                    .put("side",side(bill.subType())).putNull("execution")
                    .putNull("reference").putNull("estimated")
                    .put("estimateUnavailableReason",matchUnavailableReason == null
                            ? "FILL_NOT_MATCHED" : matchUnavailableReason);
            reconciliation.putNull("billIdMatched").putNull("feeMatched").putNull("realizedPnlMatched")
                    .putNull("priceQuantityMatched").put("reconciled",false);
            return item;
        }
        String clientId = textOrNull(fill.path("clientOrderId"));
        String exchangeTradeId = textOrNull(fill.path("exchangeTradeId"));
        String fillId = textOrNull(fill.path("tradeId"));
        String orderId = fill.path("orderId").asText("");
        if (!orderId.isBlank()) item.put("orderId",orderId);
        item.put("clientOrderId",clientId).put("exchangeTradeId",exchangeTradeId).put("fillId",fillId);
        JsonNode intent = intents.find(fill);
        String side = side(bill.subType());
        String effect = positionEffect(bill.subType(),intent);
        String fillSide = fillDirection(fill);
        String intentSide = intentDirection(intent);
        String intentEffect = intent == null ? null : textOrNull(intent.path("offset"));
        item.put("positionEffect",effect).put("side",side);
        BigDecimal fee = decimal(fill.path("fee"));
        BigDecimal pnl = decimal(fill.path("realizedPnl"));
        boolean opening = "OPEN".equals(effect);
        boolean feeMatched = fee != null && "USDT".equals(fill.path("feeCcy").asText())
                && bill.fee().compareTo(fee) == 0;
        boolean pnlMatched = pnl != null ? bill.pnl().compareTo(pnl) == 0
                : opening && bill.pnl().signum() == 0;
        Boolean billIdMatched = fill.path("billId").isTextual()
                ? bill.billId().equals(fill.path("billId").asText()) : null;
        BigDecimal price = decimal(fill.path("price"));
        BigDecimal contracts = decimal(fill.path("volume"));
        Boolean priceQuantityMatched = priceQuantityMatched(bill,price,contracts);
        boolean baseMatched = bill.instId().equals(fill.path("instId").asText())
                && (bill.orderId().isBlank() || bill.orderId().equals(orderId))
                && !Boolean.FALSE.equals(billIdMatched) && feeMatched && pnlMatched
                && !Boolean.FALSE.equals(priceQuantityMatched);
        boolean fillSideKnown = !"UNKNOWN".equals(fillSide);
        boolean fillSideMatches = fillSideKnown && side.equals(fillSide);
        boolean effectKnown = !"UNKNOWN".equals(effect);
        boolean intentEffectKnown = intent == null
                || intentEffect != null && Set.of("OPEN","CLOSE").contains(intentEffect);
        boolean intentEffectMatches = intent == null || effect.equals(intentEffect);
        boolean intentSideKnown = intent == null || !"UNKNOWN".equals(intentSide);
        boolean intentSideMatches = intent == null || side.equals(intentSide);
        boolean reconciled = baseMatched && fillSideMatches && effectKnown
                && intentEffectKnown && intentEffectMatches
                && intentSideKnown && intentSideMatches;
        reconciliation.put("billIdMatched",billIdMatched).put("feeMatched",feeMatched)
                .put("realizedPnlMatched",pnlMatched).put("priceQuantityMatched",priceQuantityMatched)
                .put("reconciled",reconciled);

        JsonNode specification = specification(bill.instId(),specifications);
        BigDecimal contractValue = contractValue(specification);
        boolean executionValid = price != null && price.signum() > 0 && contracts != null
                && contracts.signum() > 0 && contractValue != null && contractValue.signum() > 0;
        ObjectNode execution = executionValid ? item.putObject("execution") : null;
        if (execution != null) {
            BigDecimal baseQuantity = contracts.multiply(contractValue);
            execution.put("price",price).put("contracts",contracts).put("contractValue",contractValue)
                    .put("baseQuantity",baseQuantity).put("notionalUsdt",price.multiply(baseQuantity))
                    .put("source","FILL_HISTORY");
        } else item.putNull("execution");

        String reason = null;
        if (!baseMatched) reason = "FILL_BILL_MISMATCH";
        else if ("UNKNOWN".equals(side)) reason = "SIDE_UNKNOWN";
        else if ("UNKNOWN".equals(fillSide)) reason = "SIDE_UNKNOWN";
        else if (!side.equals(fillSide)) reason = "SIDE_CONFLICT";
        else if ("UNKNOWN".equals(effect)) reason = "POSITION_EFFECT_UNKNOWN";
        else if (intent != null && !intentEffectKnown) reason = "POSITION_EFFECT_UNKNOWN";
        else if (intent != null && !effect.equals(intentEffect)) reason = "POSITION_EFFECT_CONFLICT";
        else if (intent != null && "UNKNOWN".equals(intentSide)) reason = "SIDE_UNKNOWN";
        else if (intent != null && !side.equals(intentSide)) reason = "SIDE_CONFLICT";
        else if (!executionValid) reason = price == null || contracts == null || price.signum() <= 0 || contracts.signum() <= 0
                ? "EXECUTION_DETAIL_INVALID" : "CONTRACT_SPEC_UNAVAILABLE";
        else if (intent == null) reason = "ORDER_INTENT_NOT_FOUND";
        if (intent != null && !"UNKNOWN".equals(side)) {
            ObjectNode reference = reference(intent,fill,side);
            if (reference == null) {
                if (reason == null) reason = "QUOTE_NOT_RECORDED";
                item.putNull("reference").putNull("estimated");
            } else {
                if (reason == null && intent.path("postOnly").asBoolean(false)) reason = "PASSIVE_ORDER_PLACEMENT_ONLY";
                if (reason == null && !IMMEDIATE_POLICIES.contains(intent.path("executionPolicy").asText())) reason = "EXECUTION_POLICY_UNKNOWN";
                if (reason == null && !reference.path("withinExecutionWindow").asBoolean()) reason = "REFERENCE_OUTSIDE_EXECUTION_WINDOW";
                reference.put("usedForExecutionEstimate",reason == null).put("reason",reason)
                        .remove("withinExecutionWindow");
                item.set("reference",reference);
                if (reason == null && executionValid) {
                    ObjectNode estimated = estimate(reference,execution,side,price,contractValue,contracts);
                    item.set("estimated",estimated);
                } else item.putNull("estimated");
            }
        } else {
            if (reason == null) reason = "ORDER_INTENT_NOT_FOUND";
            item.putNull("reference").putNull("estimated");
        }
        item.put("estimateUnavailableReason",reason);
        return item;
    }

    private JsonNode specification(String instId, Map<String,JsonNode> cache) {
        if (cache.containsKey(instId)) {
            JsonNode value = cache.get(instId);
            return value == null || value.isNull() ? null : value;
        }
        JsonNode specification = gateway.cachedInstrument(instId);
        if (specification == null) {
            try { specification = gateway.instrument(instId); }
            catch (RuntimeException exception) { specification = null; }
        }
        cache.put(instId,specification);
        return specification;
    }

    private ObjectNode reference(JsonNode intent, JsonNode fill, String side) {
        JsonNode source = intent.path("costReference");
        if (!source.isObject()) return null;
        BigDecimal bid = decimal(source.path("bid"));
        BigDecimal ask = decimal(source.path("ask"));
        Instant quoteAt;
        Instant fillAt;
        try {
            quoteAt = Instant.parse(source.path("quoteAt").asText());
            fillAt = Instant.parse(fill.path("datetime").asText());
        } catch (RuntimeException exception) { return null; }
        if (!"ARRIVAL_BOOK".equals(source.path("source").asText())
                || bid == null || ask == null || bid.signum() <= 0 || bid.compareTo(ask) >= 0) return null;
        BigDecimal mid = bid.add(ask).divide(TWO,12,RoundingMode.HALF_UP);
        BigDecimal nearTouch = "BUY".equals(side) ? ask : bid;
        BigDecimal spread = ask.subtract(bid);
        long lag = fillAt.toEpochMilli() - quoteAt.toEpochMilli();
        return mapper.createObjectNode().put("source","ARRIVAL_BOOK")
                .put("usedForExecutionEstimate",false).putNull("reason")
                .put("quoteAt",quoteAt.toString()).put("quoteAtMillis",quoteAt.toEpochMilli())
                .put("quoteLagMillis",lag).put("bid",bid).put("ask",ask).put("mid",mid)
                .put("nearTouch",nearTouch).put("quotedSpreadPrice",spread)
                .put("quotedSpreadBps",bps(spread,mid))
                .put("withinExecutionWindow",lag >= 0 && lag <= MAX_ESTIMATE_QUOTE_AGE_MILLIS);
    }

    private ObjectNode estimate(ObjectNode reference, ObjectNode execution, String side,
                                BigDecimal price, BigDecimal contractValue, BigDecimal contracts) {
        BigDecimal bid = reference.path("bid").decimalValue(), ask = reference.path("ask").decimalValue();
        BigDecimal mid = reference.path("mid").decimalValue();
        BigDecimal halfSpreadPrice = ask.subtract(bid).divide(TWO,12,RoundingMode.HALF_UP);
        BigDecimal residualPrice = "BUY".equals(side) ? price.subtract(ask) : bid.subtract(price);
        BigDecimal totalPrice = halfSpreadPrice.add(residualPrice);
        BigDecimal baseQuantity = contracts.multiply(contractValue);
        BigDecimal halfSpreadUsdt = halfSpreadPrice.multiply(baseQuantity);
        BigDecimal slippageUsdt = residualPrice.multiply(baseQuantity);
        BigDecimal totalDeviationUsdt = totalPrice.multiply(baseQuantity);
        return mapper.createObjectNode().put("benchmark","ORDER_INTENT_QUOTE_MID")
                .put("costSign","POSITIVE_ADVERSE").put("includedInActualNet",false)
                .put("halfSpreadBps",bps(halfSpreadPrice,mid)).put("halfSpreadUsdt",halfSpreadUsdt)
                .put("slippageBps",bps(residualPrice,mid)).put("slippageUsdt",slippageUsdt)
                .put("totalDeviationBps",bps(totalPrice,mid)).put("totalDeviationUsdt",totalDeviationUsdt);
    }

    private static BigDecimal bps(BigDecimal amount, BigDecimal benchmark) {
        return amount.multiply(TEN_THOUSAND).divide(benchmark,12,RoundingMode.HALF_UP).stripTrailingZeros();
    }

    private static BigDecimal contractValue(JsonNode specification) {
        if (specification == null) return null;
        BigDecimal value = decimal(specification.path("ctVal"));
        JsonNode multiplierNode = specification.path("ctMult");
        BigDecimal multiplier = multiplierNode.isMissingNode() || multiplierNode.isNull()
                ? BigDecimal.ONE : decimal(multiplierNode);
        if (value == null || value.signum() <= 0 || multiplier == null || multiplier.signum() <= 0) return null;
        return value.multiply(multiplier);
    }

    private static Boolean priceQuantityMatched(TradeBill bill, BigDecimal price, BigDecimal contracts) {
        if (bill.price() == null && bill.size() == null) return null;
        if (bill.price() != null && (price == null || bill.price().compareTo(price) != 0)) return false;
        if (bill.size() != null && (contracts == null || bill.size().compareTo(contracts) != 0)) return false;
        return true;
    }

    private static String side(String subType) {
        return switch (subType) {
            case "3", "6" -> "BUY";
            case "4", "5" -> "SELL";
            default -> "UNKNOWN";
        };
    }

    private static String fillDirection(JsonNode fill) {
        String direction = fill.path("direction").asText("");
        if ("LONG".equals(direction)) return "BUY";
        if ("SHORT".equals(direction)) return "SELL";
        return "UNKNOWN";
    }

    private static String intentDirection(JsonNode intent) {
        String direction = intent == null ? "" : intent.path("direction").asText("");
        if ("LONG".equals(direction)) return "BUY";
        if ("SHORT".equals(direction)) return "SELL";
        return "UNKNOWN";
    }

    private static String positionEffect(String subType, JsonNode intent) {
        if (Set.of("3","4").contains(subType)) return "OPEN";
        if (Set.of("5","6").contains(subType)) return "CLOSE";
        if (intent != null && Set.of("OPEN","CLOSE").contains(intent.path("offset").asText()))
            return intent.path("offset").asText();
        return "UNKNOWN";
    }

    private static String textOrNull(JsonNode value) {
        String text = value == null ? "" : value.asText("");
        return text.isBlank() ? null : text;
    }

    private static FillAllocation allocateFills(List<TradeBill> bills, Map<String,JsonNode> byBill,
                                                 Map<String,List<JsonNode>> byOrder) {
        FillAllocation allocation = new FillAllocation();
        for (TradeBill bill : bills) {
            JsonNode direct = byBill.get(bill.billId());
            if (direct == null) continue;
            allocation.byBill.put(bill.billId(),allocation.claim(direct)
                    ? new FillMatch(direct,null) : new FillMatch(null,"FILL_ALREADY_ALLOCATED"));
        }
        for (TradeBill bill : bills) {
            if (allocation.byBill.containsKey(bill.billId())) continue;
            List<JsonNode> all = byOrder.get(bill.orderId());
            if (all == null || all.isEmpty()) continue;
            List<JsonNode> available = new ArrayList<>();
            boolean anyUnclaimedId = false;
            for (JsonNode candidate : all)
                if (candidate.path("billId").asText("").isBlank()) {
                    anyUnclaimedId = true;
                    if (!allocation.used.contains(candidate.path("tradeId").asText("")))
                        available.add(candidate);
                }
            if (available.isEmpty()) {
                if (anyUnclaimedId)
                    allocation.byBill.put(bill.billId(),new FillMatch(null,"FILL_ALREADY_ALLOCATED"));
                continue;
            }
            if (available.size() > 1) {
                allocation.byBill.put(bill.billId(),new FillMatch(null,"FILL_ASSIGNMENT_AMBIGUOUS"));
                continue;
            }
            JsonNode candidate = available.getFirst();
            if (!allocation.claim(candidate)) continue;
            allocation.byBill.put(bill.billId(),new FillMatch(candidate,null));
        }
        return allocation;
    }

    private static BigDecimal decimal(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) return null;
        try { return value.isNumber() ? value.decimalValue() : new BigDecimal(value.asText()); }
        catch (RuntimeException exception) { return null; }
    }

    public synchronized JsonNode strategyIncome() {
        ObjectNode account = (ObjectNode) income();
        JsonNode snapshot;
        try { snapshot = gateway.state(); }
        catch (RuntimeException exception) { snapshot = mapper.createObjectNode(); }
        ObjectNode report = QuantStrategyIncome.report(mapper, account, cachedBills, repository.incomeSessions(), repository::links,
                snapshot, Instant.parse(account.path("from").asText()));
        if (cachedRevision != gateway.accountRevision()) throw invalid();
        return report.put("environment", environment.name()).put("scope", environment.name() + "_STRATEGIES_7D");
    }

    record AttributionInput(String environment, String from, String asOf, long asOfMillis, boolean complete,
                            String message, BigDecimal netRealizedPnl, BigDecimal grossRealizedPnl,
                            BigDecimal tradingFees, BigDecimal fundingPnl, String billSetDigest,
                            List<JsonNode> billRows, List<JsonNode> fills,
                            boolean fillScanComplete, int fillDuplicateCount, String fillSetDigest) { }

    synchronized AttributionInput attributionInput() {
        ObjectNode account = (ObjectNode) income();
        String from = account.path("from").asText();
        String asOf = account.path("asOf").asText();
        long asOfMillis = account.path("asOfMillis").asLong();
        if (!account.path("complete").asBoolean(false)) {
            return new AttributionInput(environment.name(), from, asOf, asOfMillis, false,
                    account.path("message").asText("收益账单未完整读取，盈利来源暂不归因。"),
                    null, null, null, null, null, List.copyOf(cachedBillRows), List.of(), false, 0, null);
        }
        long begin = Instant.parse(from).toEpochMilli();
        FillScan scan = scanFills(begin, asOfMillis);
        String digest = scan.complete ? fillSetDigest(scan.unique) : null;
        return new AttributionInput(environment.name(), from, asOf, asOfMillis, scan.complete,
                scan.complete ? account.path("message").asText("")
                        : "近7天成交历史未读完，盈利来源暂不归因。",
                account.path("netRealizedPnl").decimalValue(),
                account.path("grossRealizedPnl").decimalValue(),
                account.path("tradingFees").decimalValue(),
                account.path("fundingPnl").decimalValue(),
                account.path("reconciliation").path("billSetDigest").asText(null),
                List.copyOf(cachedBillRows), List.copyOf(scan.fills), scan.complete, scan.duplicateCount, digest);
    }
    private static BigDecimal number(JsonNode row,String field,boolean required) {
        String value=row.path(field).asText("");
        if(value.isBlank() && !required)return BigDecimal.ZERO;
        try{return new BigDecimal(value);}catch(RuntimeException e){throw invalid();}
    }
    private static BigDecimal optionalNumber(JsonNode row,String field) {
        String value=row.path(field).asText("");
        if(value.isBlank()) return null;
        try{return new BigDecimal(value);}catch(RuntimeException e){throw invalid();}
    }
    private static void requirePage(JsonNode rows) {
        if(rows==null || !rows.isArray() || rows.size()>100) throw invalid();
    }
    private static String billSetDigest(TreeMap<String,JsonNode> rows) {
        StringBuilder canonical = new StringBuilder();
        rows.forEach((id,row) -> {
            canonical.append(id);
            for (String field : BILL_DIGEST_FIELDS)
                canonical.append('\u001f').append(row.path(field).asText(""));
            canonical.append('\u001e');
        });
        return sha256(canonical.toString());
    }
    private static String fillSetDigest(TreeMap<String,JsonNode> rows) {
        StringBuilder canonical = new StringBuilder();
        rows.forEach((id,row) -> {
            canonical.append(id);
            for (String field : FILL_DIGEST_FIELDS)
                canonical.append('\u001f').append(row.path(field).asText(""));
            canonical.append('\u001e');
        });
        return sha256(canonical.toString());
    }
    private static String sha256(String canonical) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
    private static ResponseStatusException invalid(){return new ResponseStatusException(HttpStatus.BAD_GATEWAY,"实际收益账单不完整或无效，暂不显示净收益。");}
}
