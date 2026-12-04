package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static com.stockvision.quant.QuantLiveModels.Session;

final class QuantStrategyIncome {
    record Bill(String instrument, String order, String margin, boolean trade, boolean funding, BigDecimal pnl, BigDecimal fee) { }
    private static final BigDecimal ZERO = BigDecimal.ZERO;

    private static class Totals {
        private final Session session;
        private BigDecimal position = ZERO, gross = ZERO, fees = ZERO, funding = ZERO;
        private int executions;
        private boolean fundingKnown = true;
        Totals(Session session) { this.session = session; }
    }

    private QuantStrategyIncome() { }

    static ObjectNode report(ObjectMapper mapper, ObjectNode account, List<Bill> bills, List<Session> sessions,
                           Function<Session, List<QuantLiveRepository.Owned>> orders, JsonNode broker, Instant from) {
        Map<String, Totals> totals = new LinkedHashMap<>();
        Map<String, Totals> byOrder = new HashMap<>();
        Set<String> ambiguousOrders = new HashSet<>();
        Set<String> externalActivity = new HashSet<>();
        for (Session session : sessions) {
            Totals total = new Totals(session);
            totals.put(session.sessionId(), total);
            if (session.flatReconciledAt() != null && !session.flatReconciledAt().isBefore(from)) externalActivity.add(session.instId());
            for (QuantLiveRepository.Owned link : orders.apply(session)) {
                JsonNode order = link.order();
                if (order == null) continue;
                String id = order.path("orderId").asText();
                if (!id.isBlank() && byOrder.putIfAbsent(id, total) != null) ambiguousOrders.add(id);
                if (session.flatReconciledAt() == null) {
                    BigDecimal filled = order.path("traded").decimalValue();
                    switch (order.path("direction").asText()) {
                        case "LONG" -> total.position = total.position.add(filled);
                        case "SHORT" -> total.position = total.position.subtract(filled);
                        default -> externalActivity.add(session.instId());
                    }
                }
            }
        }

        Map<String, BigDecimal> funding = new HashMap<>();
        for (Bill bill : bills) {
            if (bill.funding()) {
                funding.merge(bill.instrument(), bill.pnl().add(bill.fee()), BigDecimal::add);
                if (!"isolated".equals(bill.margin())) externalActivity.add(bill.instrument());
            } else if (bill.trade()) {
                Totals owner = byOrder.get(bill.order());
                if (owner == null || ambiguousOrders.contains(bill.order()) || !owner.session.instId().equals(bill.instrument())) {
                    externalActivity.add(bill.instrument());
                } else {
                    owner.executions++;
                    owner.gross = owner.gross.add(bill.pnl());
                    owner.fees = owner.fees.add(bill.fee());
                    if (!"isolated".equals(bill.margin())) externalActivity.add(bill.instrument());
                }
            } else if (!bill.instrument().isBlank()) {
                externalActivity.add(bill.instrument());
            }
        }

        Map<String, BigDecimal> actual = new HashMap<>();
        boolean brokerVerified = broker.path("connection").path("connected").asBoolean() && broker.path("positions").isArray();
        for (JsonNode position : broker.path("positions")) {
            String instrument = position.path("instId").asText();
            if (!position.path("volume").isNumber() || !"isolated".equals(position.path("marginMode").asText())) {
                externalActivity.add(instrument);
            } else actual.merge(instrument, position.path("volume").decimalValue(), BigDecimal::add);
        }
        if (funding.containsKey("")) totals.values().forEach(total -> total.fundingKnown = false);
        BigDecimal unattributed = ZERO;
        boolean complete = account.path("complete").asBoolean();
        for (var row : funding.entrySet()) {
            String instrument = row.getKey();
            var candidates = totals.values().stream().filter(total -> total.session.instId().equals(instrument)).toList();
            var owners = candidates.stream().filter(total -> total.executions > 0 || total.position.signum() != 0).toList();
            if (complete && brokerVerified && owners.size() == 1 && !externalActivity.contains(instrument) && !externalActivity.contains("")
                    && owners.getFirst().position.compareTo(actual.getOrDefault(instrument, ZERO)) == 0) {
                owners.getFirst().funding = row.getValue();
            } else {
                unattributed = unattributed.add(row.getValue());
                candidates.forEach(total -> total.fundingKnown = false);
            }
        }

        ObjectNode result = mapper.createObjectNode().put("currency", "USDT")
                .put("from", account.path("from").asText()).put("asOf", account.path("asOf").asText())
                .put("complete", complete).put("unattributedFundingPnl", unattributed);
        var rows = result.putArray("strategies");
        BigDecimal attributedNet = ZERO;
        for (Totals total : totals.values()) {
            Session session = total.session;
            if (total.executions == 0 && total.position.signum() == 0 && session.updatedAt().isBefore(from)) continue;
            var item = rows.addObject().put("sessionId", session.sessionId()).put("instId", session.instId())
                    .put("templateId", session.templateId()).put("strategyName", session.strategyName()).put("bar", session.bar())
                    .put("tradeBillCount", total.executions).put("grossRealizedPnl", total.gross).put("tradingFees", total.fees);
            if (complete && total.fundingKnown) {
                BigDecimal net = total.gross.add(total.fees).add(total.funding);
                item.put("fundingPnl", total.funding).put("netRealizedPnl", net);
                attributedNet = attributedNet.add(net);
            } else item.putNull("fundingPnl").putNull("netRealizedPnl");
        }
        JsonNode accountNet = account.path("netRealizedPnl");
        if (complete && accountNet.isNumber())
            result.put("unattributedNetRealizedPnl", accountNet.decimalValue().subtract(attributedNet));
        else result.putNull("unattributedNetRealizedPnl");
        return result;
    }
}
