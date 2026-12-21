package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

final class OkxQuantEquitySnapshotSource implements QuantEquitySnapshotSource {
    private static final Duration MAX_VERIFIABLE_FLOW_SPAN = Duration.ofDays(7);
    private static final int PAGE_SIZE = 100;

    private final OkxTradingGateway gateway;
    private final ObjectMapper mapper;
    private final QuantEquitySnapshotProperties properties;

    OkxQuantEquitySnapshotSource(OkxTradingGateway gateway, ObjectMapper mapper,
                                 QuantEquitySnapshotProperties properties) {
        this.gateway = gateway;
        this.mapper = mapper;
        this.properties = properties;
    }

    @Override
    public OkxTradingEnvironment environment() {
        return gateway.environment();
    }

    @Override
    public String accountId() {
        return gateway.stableAccountId();
    }

    @Override
    public long credentialVersion() {
        return gateway.accountRevision();
    }

    @Override
    public Observation observe() {
        try {
            JsonNode snapshot = gateway.equitySnapshot();
            return new Observation(
                    textOrNull(snapshot, "accountId"),
                    snapshot.path("connected").asBoolean(false),
                    decimalOrNull(snapshot, "equityUsdt"),
                    snapshot.path("valuationComplete").asBoolean(false),
                    decimalOrNull(snapshot, "marginUsedUsdt"),
                    snapshot.path("marginComplete").asBoolean(false),
                    snapshot.path("connected").asBoolean(false) ? "OK" : "ACCOUNT_DISCONNECTED");
        } catch (RuntimeException exception) {
            return new Observation(accountId(), false, null, false, null, false, "ACCOUNT_READ_FAILED");
        }
    }

    @Override
    public TransferFlow transferFlow(Instant fromExclusive, Instant toInclusive) {
        if (!fromExclusive.isBefore(toInclusive)) {
            return fromExclusive.equals(toInclusive)
                    ? new TransferFlow(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0, digest(Map.of()),
                    true, "OK")
                    : TransferFlow.unavailable("INVALID_FLOW_WINDOW");
        }
        if (Duration.between(fromExclusive, toInclusive).compareTo(MAX_VERIFIABLE_FLOW_SPAN) > 0) {
            return TransferFlow.unavailable("FLOW_WINDOW_TOO_LONG");
        }
        long fromMs = fromExclusive.toEpochMilli();
        long toMs = toInclusive.toEpochMilli();
        TreeMap<String, FlowBill> unique = new TreeMap<>();
        HashMap<String, String> signatures = new HashMap<>();
        String cursor = null;
        int pages = 0;
        long started = System.nanoTime();
        boolean scanComplete = false;
        while (pages < properties.getMaxFlowPages()
                && System.nanoTime() - started < Duration.ofMillis(properties.getFlowScanBudgetMs()).toNanos()) {
            pages++;
            JsonNode rows;
            try {
                rows = gateway.transferBills(fromMs, toMs, cursor);
            } catch (RuntimeException exception) {
                return TransferFlow.unavailable("FLOW_READ_FAILED");
            }
            if (rows == null || !rows.isArray() || rows.size() > PAGE_SIZE) {
                return TransferFlow.unavailable("FLOW_RESPONSE_INVALID");
            }
            for (JsonNode row : rows) {
                if (!row.isObject()) return TransferFlow.unavailable("FLOW_RESPONSE_INVALID");
                String billId = row.path("billId").asText("");
                if (!billId.matches("[0-9]{1,40}")) return TransferFlow.unavailable("FLOW_RESPONSE_INVALID");
                long ts;
                try {
                    ts = Long.parseLong(row.path("ts").asText());
                } catch (RuntimeException exception) {
                    return TransferFlow.unavailable("FLOW_RESPONSE_INVALID");
                }
                String signature;
                try {
                    signature = mapper.writeValueAsString(row);
                } catch (Exception exception) {
                    return TransferFlow.unavailable("FLOW_RESPONSE_INVALID");
                }
                String previous = signatures.putIfAbsent(billId, signature);
                if (previous != null) {
                    if (!previous.equals(signature)) return TransferFlow.unavailable("FLOW_CONFLICT");
                    continue;
                }
                if (ts <= fromMs || ts > toMs) continue;
                if (!"1".equals(row.path("type").asText())
                        || !"USDT".equals(row.path("ccy").asText())) {
                    return TransferFlow.unavailable("FLOW_CLASSIFICATION_FAILED");
                }
                String subType = row.path("subType").asText("");
                if (!subType.equals("11") && !subType.equals("12")) {
                    return TransferFlow.unavailable("FLOW_CLASSIFICATION_FAILED");
                }
                BigDecimal amount;
                try {
                    amount = new BigDecimal(row.path("balChg").asText());
                } catch (RuntimeException exception) {
                    return TransferFlow.unavailable("FLOW_AMOUNT_INVALID");
                }
                boolean incoming = subType.equals("11");
                if ((incoming && amount.signum() <= 0) || (!incoming && amount.signum() >= 0)) {
                    return TransferFlow.unavailable("FLOW_AMOUNT_INVALID");
                }
                unique.put(billId, new FlowBill(billId, ts, subType, amount));
            }
            if (rows.size() < PAGE_SIZE) {
                scanComplete = true;
                break;
            }
            String next = rows.get(PAGE_SIZE - 1).path("billId").asText("");
            if (next.equals(cursor)) return TransferFlow.unavailable("FLOW_CURSOR_INVALID");
            cursor = next;
        }
        if (!scanComplete) return TransferFlow.unavailable("FLOW_SCAN_INCOMPLETE");
        BigDecimal inflow = BigDecimal.ZERO;
        BigDecimal outflow = BigDecimal.ZERO;
        for (FlowBill bill : unique.values()) {
            if (bill.amount().signum() > 0) inflow = inflow.add(bill.amount());
            else outflow = outflow.add(bill.amount());
        }
        return new TransferFlow(inflow, outflow, inflow.add(outflow), unique.size(), digest(unique), true, "OK");
    }

    private static String digest(Map<String, FlowBill> bills) {
        StringBuilder canonical = new StringBuilder();
        for (FlowBill bill : bills.values()) {
            canonical.append(bill.billId()).append('|')
                    .append(bill.ts()).append('|')
                    .append(bill.subType()).append('|')
                    .append(bill.amount().stripTrailingZeros().toPlainString()).append('\n');
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        String value = node.path(field).asText("");
        return value.isBlank() ? null : value;
    }

    private static BigDecimal decimalOrNull(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isNumber() ? value.decimalValue() : null;
    }

    private record FlowBill(String billId, long ts, String subType, BigDecimal amount) { }
}
