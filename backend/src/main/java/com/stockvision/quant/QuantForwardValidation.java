package com.stockvision.quant;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure item-29 evaluator. It receives immutable archives only and never calls the exchange.
 * A closed trade is one managed position cycle, not one closing bill.
 */
final class QuantForwardValidation {
    static final String ENVIRONMENT = "DEMO";
    static final int MIN_DURATION_DAYS = 90;
    static final int MIN_CLOSED_TRADES = 20;
    static final String EVIDENCE_MODEL_VERSION = "V12-FORWARD-EVIDENCE-2";
    static final String RESULT_MODEL_VERSION = "V12-FORWARD-MODEL-2";

    enum Verdict {
        RUNNING_HEALTHY,
        OBSERVING,
        INSUFFICIENT_SAMPLE,
        PASSED,
        FAILED
    }

    enum RunHealth {
        HEALTHY,
        STALE,
        DEGRADED,
        STOPPED,
        UNKNOWN,
        NOT_STARTED
    }

    record Criteria(int minDurationDays, int minClosedTrades, BigDecimal minNetProfitUsdt,
                    BigDecimal maxTradingCostUsdt, BigDecimal maxRealizedDrawdownUsdt,
                    int maxEvidenceGapSeconds) {
        Criteria {
            if (minDurationDays < MIN_DURATION_DAYS || minDurationDays > 3650) {
                throw new IllegalArgumentException("最短观察期限必须为 90 至 3650 天。");
            }
            if (minClosedTrades < MIN_CLOSED_TRADES || minClosedTrades > 1_000_000) {
                throw new IllegalArgumentException("最少平仓样本必须为 20 至 1000000 笔。");
            }
            minNetProfitUsdt = finite(minNetProfitUsdt, "成本后净收益下限");
            maxTradingCostUsdt = finite(maxTradingCostUsdt, "最大交易成本");
            maxRealizedDrawdownUsdt = finite(maxRealizedDrawdownUsdt, "最大已实现回撤");
            if (minNetProfitUsdt.signum() <= 0) {
                throw new IllegalArgumentException("成本后净收益下限必须大于 0。");
            }
            if (maxTradingCostUsdt.signum() < 0 || maxRealizedDrawdownUsdt.signum() < 0) {
                throw new IllegalArgumentException("交易成本与回撤上限不能为负。");
            }
            if (maxEvidenceGapSeconds < 60 || maxEvidenceGapSeconds > 86_400) {
                throw new IllegalArgumentException("采样最大间隔必须为 60 至 86400 秒。");
            }
        }
    }

    record Position(String instId, String posSide, BigDecimal quantity, BigDecimal averagePrice) {
        Position {
            instId = requiredText(instId, "基线持仓合约");
            posSide = requiredText(posSide, "基线持仓方向").toUpperCase();
            quantity = finite(quantity, "基线持仓数量");
            averagePrice = quantity.signum() == 0 ? BigDecimal.ZERO
                    : finite(averagePrice, "基线持仓均价");
        }
    }

    record Baseline(Instant frozenAt, List<Position> positions, String positionDigest,
                    String positionJson, int orderCount, String orderDigest, int pendingOrderCount,
                    String pendingOrderDigest, String pendingOrderJson, String ledgerStatus,
                    Instant ledgerCoveredFrom, Instant ledgerCoveredTo, String ledgerDigest,
                    String sourceDigest) {
        Baseline {
            frozenAt = requiredInstant(frozenAt, "基线冻结时间");
            positions = positions == null ? List.of() : List.copyOf(positions);
            positionDigest = requiredDigest(positionDigest, "基线持仓摘要");
            positionJson = requiredText(positionJson, "基线持仓");
            if (orderCount < 0 || pendingOrderCount < 0) {
                throw new IllegalArgumentException("基线订单数量不能为负。");
            }
            orderDigest = requiredDigest(orderDigest, "基线订单摘要");
            pendingOrderDigest = requiredDigest(pendingOrderDigest, "基线挂单摘要");
            pendingOrderJson = requiredText(pendingOrderJson, "基线挂单");
            ledgerStatus = requiredText(ledgerStatus, "基线账单状态");
            ledgerDigest = requiredDigest(ledgerDigest, "基线账单摘要");
            sourceDigest = requiredDigest(sourceDigest, "基线来源摘要");
        }
    }

    record Observation(String observationId, String environment, String accountId, String sessionId,
                       String lifecycleVersionId, String strategyDigest, String contentDigest,
                       long lifecycleBoundAtMs, String templateId, String strategyName, String instId,
                       String bar, String parametersDigest, Instant startAt, Instant frozenAt,
                       String frozenBy, Criteria criteria, String criteriaDigest,
                       String evidenceModelVersion, Baseline baseline) {
        Observation {
            observationId = requiredText(observationId, "观察编号");
            environment = requiredText(environment, "环境");
            accountId = requiredText(accountId, "账户范围");
            sessionId = requiredText(sessionId, "策略实例");
            lifecycleVersionId = requiredText(lifecycleVersionId, "生命周期版本");
            strategyDigest = requiredDigest(strategyDigest, "策略摘要");
            contentDigest = requiredDigest(contentDigest, "版本内容摘要");
            if (lifecycleBoundAtMs <= 0) throw new IllegalArgumentException("生命周期绑定时间缺失。");
            templateId = requiredText(templateId, "策略模板");
            strategyName = requiredText(strategyName, "策略名称");
            instId = requiredText(instId, "交易标的");
            bar = requiredText(bar, "周期");
            parametersDigest = requiredText(parametersDigest, "参数摘要");
            startAt = requiredInstant(startAt, "观察起点");
            frozenAt = requiredInstant(frozenAt, "冻结时间");
            frozenBy = requiredText(frozenBy, "冻结人");
            criteria = requiredValue(criteria, "冻结标准");
            criteriaDigest = requiredDigest(criteriaDigest, "标准摘要");
            evidenceModelVersion = requiredText(evidenceModelVersion, "证据模型版本");
            if (frozenAt.isAfter(startAt)) {
                throw new IllegalArgumentException("观察标准必须在观察起点前冻结。");
            }
        }
    }

    record SessionState(String status, Instant updatedAt, String lifecycleVersionId,
                        String strategyDigest) { }

    record Event(Instant occurredAt, String eventType, String sessionStatus, String sessionId,
                 String observationId, String lifecycleVersionId, String evidenceDigest) { }

    record Sample(Instant sampledAt, String samplingKey, String sessionStatus, Instant sessionUpdatedAt,
                  String ledgerStatus, Instant ledgerCoveredFrom, Instant ledgerCoveredTo,
                  String lifecycleVersionId, Instant baselineFrozenAt, int eventCount,
                  String eventDigest, int fillCount, String fillDigest, int billCount,
                  String billDigest, boolean fillScanComplete, String evidenceModelVersion,
                  String evidenceDigest) {
        Sample {
            sampledAt = requiredInstant(sampledAt, "采样时间");
            samplingKey = requiredText(samplingKey, "采样幂等键");
            sessionStatus = requiredText(sessionStatus, "采样实例状态");
            ledgerStatus = requiredText(ledgerStatus, "采样账单状态");
            lifecycleVersionId = requiredText(lifecycleVersionId, "采样版本");
            eventDigest = requiredDigest(eventDigest, "采样事件摘要");
            fillDigest = requiredDigest(fillDigest, "采样成交摘要");
            billDigest = requiredDigest(billDigest, "采样账单摘要");
            evidenceModelVersion = requiredText(evidenceModelVersion, "采样证据模型");
            evidenceDigest = requiredDigest(evidenceDigest, "采样证据摘要");
        }
    }

    record OrderLink(String sessionId, String lifecycleVersionId, String strategyDigest, String instId,
                     String orderId, String clientOrderId, String posSide, boolean reduceOnly,
                     String offset, BigDecimal volume, BigDecimal traded, Instant createdAt) {
        OrderLink {
            sessionId = requiredText(sessionId, "订单所属实例");
            instId = requiredText(instId, "订单合约");
            createdAt = requiredInstant(createdAt, "订单创建时间");
        }
    }

    record Fill(String environment, String accountId, String exchangeTradeId, String billId,
                String orderId, String clientOrderId, String instId, String side, String posSide,
                BigDecimal size, BigDecimal price, BigDecimal fee, String feeCurrency,
                BigDecimal realizedPnl, Instant fillAt) {
        Fill {
            environment = requiredText(environment, "成交环境");
            accountId = requiredText(accountId, "成交账户");
            exchangeTradeId = requiredText(exchangeTradeId, "成交编号");
            orderId = requiredText(orderId, "成交委托");
            instId = requiredText(instId, "成交合约");
            side = requiredText(side, "成交方向").toUpperCase();
            posSide = requiredText(posSide, "成交仓位方向").toUpperCase();
            size = finite(size, "成交数量");
            price = finite(price, "成交价格");
            fee = finite(fee, "成交手续费");
            feeCurrency = requiredText(feeCurrency, "手续费币种").toUpperCase();
            realizedPnl = finite(realizedPnl, "成交实现盈亏");
            fillAt = requiredInstant(fillAt, "成交时间");
            if (!Set.of("BUY", "SELL").contains(side)) {
                throw new IllegalArgumentException("成交方向必须为 BUY 或 SELL。");
            }
            if (!Set.of("LONG", "SHORT", "NET").contains(posSide)) {
                throw new IllegalArgumentException("成交仓位方向必须为 LONG、SHORT 或 NET。");
            }
            if (size.signum() <= 0 || price.signum() <= 0) {
                throw new IllegalArgumentException("成交数量和价格必须大于 0。");
            }
        }
    }

    record Bill(String billId, Instant ts, String environment, String accountId, String type,
                String subType, String ccy, String instId, String orderId, String clientOrderId,
                String fillId, BigDecimal pnl, BigDecimal fee, BigDecimal balanceChange,
                BigDecimal size, BigDecimal price) {
        Bill {
            billId = requiredText(billId, "账单编号");
            ts = requiredInstant(ts, "账单时间");
            environment = requiredText(environment, "账单环境");
            accountId = requiredText(accountId, "账单账户");
            type = requiredText(type, "账单类型");
            subType = text(subType);
            ccy = text(ccy).toUpperCase();
            instId = text(instId);
            orderId = text(orderId);
            clientOrderId = text(clientOrderId);
            fillId = text(fillId);
        }
    }

    record Gap(Instant from, Instant to, String reason) { }

    record MatchedFill(String fillId, String billId, String orderId, String clientOrderId,
                       String instId, String side, String posSide, Instant ts, String executionKind,
                       String roundTripId, BigDecimal size, BigDecimal pnl, BigDecimal fee,
                       BigDecimal net) { }

    record RoundTrip(String roundTripId, String instId, String direction, Instant openedAt,
                     Instant closedAt, BigDecimal openQuantity, BigDecimal closedQuantity,
                     int openFillCount, int closeFillCount, BigDecimal grossPnl, BigDecimal fees,
                     BigDecimal funding, BigDecimal net, String status, List<String> fillIds,
                     List<String> billIds) { }

    record Result(Verdict verdict, RunHealth runHealth, Instant asOf, Instant requiredEndAt,
                  Instant cutoffAt, boolean durationSatisfied, boolean sampleSatisfied, boolean passed,
                  boolean windowReadyToSeal, boolean currentPassBlockedByStale,
                  long validObservationSeconds, long requiredObservationSeconds, int validIntervalCount,
                  int interruptionCount, int restartCount, int faultCount, int sessionEventCount,
                  int matchedBillCount, int openingBillCount, int closingFillCount, int closedTradeCount,
                  BigDecimal grossRealizedPnl, BigDecimal tradingFees, BigDecimal fundingPnl,
                  BigDecimal tradingCostsUsdt, BigDecimal netAfterCostUsdt,
                  BigDecimal realizedDrawdownUsdt, int excludedPreStartCount,
                  int excludedPreStartPositionCount, int excludedPreStartPositionCloseCount,
                  int excludedManualCount, int excludedOtherVersionCount, int excludedOtherInstanceCount,
                  int excludedOtherInstrumentCount, int excludedRealCount, int excludedOtherAccountCount,
                  int excludedTransferCount, int duplicateIgnoredCount, int ambiguousMatchCount,
                  int unattributedSettlementCount, int unclassifiedCount, int unverifiedOrderCount,
                  int unverifiedFillCount, int missingFillCount, int missingBillCount,
                  int reverseFillCount, int nonUsdtBillCount, int fundingAttributedCount,
                  int fundingUnattributedCount, BigDecimal fundingExcludedUsdt,
                  BigDecimal preStartPositionPnlExcludedUsdt, boolean requiresNewObservation,
                  String orderDigest, String fillDigest, String billDigest, String eventDigest,
                  String baselineDigest, String sourceDigest, List<String> integrityFailures,
                  List<String> passFailures, List<String> warnings, List<MatchedFill> matchedFills,
                  List<RoundTrip> roundTrips, List<Sample> samples, List<Gap> gaps) { }

    private QuantForwardValidation() { }

    static String criteriaDigest(Criteria criteria) {
        return sha256(String.join("\u001f",
                "V12-FORWARD-CRITERIA-2",
                Integer.toString(criteria.minDurationDays()),
                Integer.toString(criteria.minClosedTrades()),
                plain(criteria.minNetProfitUsdt()),
                plain(criteria.maxTradingCostUsdt()),
                plain(criteria.maxRealizedDrawdownUsdt()),
                Integer.toString(criteria.maxEvidenceGapSeconds())));
    }

    static String eventSetDigest(List<Event> events, Instant through) {
        StringBuilder canonical = new StringBuilder("V12-FORWARD-EVENTS-2");
        orderedEvents(events).stream()
                .filter(event -> !event.occurredAt().isAfter(through))
                .forEach(event -> canonical.append('\u001e')
                        .append(instant(event.occurredAt())).append('\u001f')
                        .append(text(event.eventType())).append('\u001f')
                        .append(text(event.sessionStatus())).append('\u001f')
                        .append(text(event.sessionId())).append('\u001f')
                        .append(text(event.observationId())).append('\u001f')
                        .append(text(event.lifecycleVersionId())));
        return sha256(canonical.toString());
    }

    static String fillSetDigest(List<Fill> fills, Instant through) {
        StringBuilder canonical = new StringBuilder("V12-FORWARD-FILLS-2");
        fills.stream()
                .filter(fill -> !fill.fillAt().isAfter(through))
                .sorted(Comparator.comparing(Fill::fillAt)
                        .thenComparing(Fill::instId).thenComparing(Fill::exchangeTradeId))
                .forEach(fill -> canonical.append('\u001e')
                        .append(fill.environment()).append('\u001f')
                        .append(fill.accountId()).append('\u001f')
                        .append(fill.instId()).append('\u001f')
                        .append(fill.exchangeTradeId()).append('\u001f')
                        .append(text(fill.billId())).append('\u001f')
                        .append(fill.orderId()).append('\u001f')
                        .append(text(fill.clientOrderId())).append('\u001f')
                        .append(fill.side()).append('\u001f')
                        .append(fill.posSide()).append('\u001f')
                        .append(plain(fill.size())).append('\u001f')
                        .append(plain(fill.price())).append('\u001f')
                        .append(plain(fill.fee())).append('\u001f')
                        .append(fill.feeCurrency()).append('\u001f')
                        .append(plain(fill.realizedPnl())).append('\u001f')
                        .append(instant(fill.fillAt())));
        return sha256(canonical.toString());
    }

    static String billSetDigest(List<Bill> bills, Instant through) {
        StringBuilder canonical = new StringBuilder("V12-FORWARD-BILLS-2");
        bills.stream()
                .filter(bill -> !bill.ts().isAfter(through))
                .sorted(Comparator.comparing(Bill::ts).thenComparing(Bill::billId))
                .forEach(bill -> canonical.append('\u001e')
                        .append(bill.billId()).append('\u001f')
                        .append(instant(bill.ts())).append('\u001f')
                        .append(bill.environment()).append('\u001f')
                        .append(bill.accountId()).append('\u001f')
                        .append(bill.type()).append('\u001f')
                        .append(text(bill.subType())).append('\u001f')
                        .append(text(bill.ccy())).append('\u001f')
                        .append(text(bill.instId())).append('\u001f')
                        .append(text(bill.orderId())).append('\u001f')
                        .append(text(bill.clientOrderId())).append('\u001f')
                        .append(text(bill.fillId())).append('\u001f')
                        .append(plainOrEmpty(bill.pnl())).append('\u001f')
                        .append(plainOrEmpty(bill.fee())).append('\u001f')
                        .append(plainOrEmpty(bill.balanceChange())).append('\u001f')
                        .append(plainOrEmpty(bill.size())).append('\u001f')
                        .append(plainOrEmpty(bill.price())));
        return sha256(canonical.toString());
    }

    static String sampleEvidenceDigest(String observationId, Instant sampledAt, String samplingKey,
                                       String sessionStatus, Instant sessionUpdatedAt,
                                       String ledgerStatus, Instant ledgerCoveredFrom,
                                       Instant ledgerCoveredTo, String lifecycleVersionId,
                                       Instant baselineFrozenAt, int eventCount, String eventDigest,
                                       int fillCount, String fillDigest, int billCount,
                                       String billDigest, boolean fillScanComplete,
                                       String evidenceModelVersion) {
        return sha256(String.join("\u001f",
                "V12-FORWARD-SAMPLE-2",
                text(observationId), instant(sampledAt), text(samplingKey), text(sessionStatus),
                instant(sessionUpdatedAt), text(ledgerStatus), instant(ledgerCoveredFrom),
                instant(ledgerCoveredTo), text(lifecycleVersionId), instant(baselineFrozenAt),
                Integer.toString(eventCount), text(eventDigest), Integer.toString(fillCount),
                text(fillDigest), Integer.toString(billCount), text(billDigest),
                Boolean.toString(fillScanComplete), text(evidenceModelVersion)));
    }

    static String sourceDigest(Observation observation, Baseline baseline, Instant cutoff,
                               String orderDigest, String fillDigest, String billDigest,
                               String eventDigest) {
        return sha256(String.join("\u001f",
                RESULT_MODEL_VERSION, observation.observationId(), observation.environment(),
                observation.accountId(), observation.sessionId(), observation.lifecycleVersionId(),
                observation.strategyDigest(), observation.contentDigest(),
                observation.criteriaDigest(), instant(observation.startAt()), instant(cutoff),
                baseline == null ? "" : baseline.sourceDigest(), text(orderDigest), text(fillDigest),
                text(billDigest), text(eventDigest)));
    }

    static String sha256(String canonical) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    static Result evaluate(Observation observation, SessionState currentSession,
                           List<Sample> inputSamples, List<OrderLink> inputLinks,
                           List<Fill> inputFills, List<Bill> inputBills, List<Event> inputEvents,
                           Instant now, Instant cutoff, List<String> mappingErrors) {
        if (observation == null || currentSession == null || now == null) {
            throw new IllegalArgumentException("前向评估输入不完整。");
        }
        Instant effectiveCutoff = cutoff == null ? now : cutoff;
        if (effectiveCutoff.isAfter(now)) throw new IllegalArgumentException("评估截止时间不能晚于当前时间。");
        List<Sample> samples = inputSamples == null ? List.of() : List.copyOf(inputSamples);
        List<OrderLink> links = inputLinks == null ? List.of() : List.copyOf(inputLinks);
        List<Fill> fills = inputFills == null ? List.of() : List.copyOf(inputFills);
        List<Bill> bills = inputBills == null ? List.of() : List.copyOf(inputBills);
        List<Event> events = inputEvents == null ? List.of() : List.copyOf(inputEvents);
        Set<String> integrity = new LinkedHashSet<>();
        Set<String> warnings = new LinkedHashSet<>();
        if (mappingErrors != null) mappingErrors.stream().filter(value -> value != null && !value.isBlank())
                .forEach(integrity::add);

        if (!ENVIRONMENT.equals(observation.environment())) integrity.add("ENVIRONMENT_NOT_DEMO");
        if (!criteriaDigest(observation.criteria()).equals(observation.criteriaDigest())) {
            integrity.add("CRITERIA_DIGEST_MISMATCH");
        }
        if (!EVIDENCE_MODEL_VERSION.equals(observation.evidenceModelVersion())) {
            integrity.add("LEGACY_EVIDENCE_MODEL_REQUIRES_NEW_OBSERVATION");
        }
        boolean versionChanged = !observation.lifecycleVersionId().equals(
                currentSession.lifecycleVersionId());
        if (versionChanged) integrity.add("VERSION_CHANGED_REQUIRES_NEW_OBSERVATION");
        if (currentSession.lifecycleVersionId() == null || currentSession.lifecycleVersionId().isBlank()) {
            integrity.add("CURRENT_VERSION_UNVERIFIED");
        } else if (!observation.strategyDigest().equals(currentSession.strategyDigest())) {
            integrity.add("CURRENT_STRATEGY_DIGEST_MISMATCH");
        }
        if ("MISSING".equals(currentSession.status())) integrity.add("STRATEGY_INSTANCE_MISSING");

        Baseline baseline = observation.baseline();
        long maxGapMillis = observation.criteria().maxEvidenceGapSeconds() * 1_000L;
        if (baseline == null) {
            integrity.add("BASELINE_NOT_FROZEN");
        } else if (baseline.frozenAt().isAfter(observation.startAt().plusMillis(maxGapMillis))) {
            integrity.add("BASELINE_FROZEN_AFTER_START_GAP");
        } else if (!"COMPLETE".equals(baseline.ledgerStatus())
                || baseline.ledgerCoveredFrom() == null
                || baseline.ledgerCoveredFrom().isAfter(observation.startAt())) {
            integrity.add("BASELINE_LEDGER_NOT_COVERED");
        }

        String orderDigest = orderDigest(links, observation.sessionId(), effectiveCutoff);
        String fillDigest = fillSetDigest(fills, effectiveCutoff);
        String billDigest = billSetDigest(bills, effectiveCutoff);
        String eventDigest = eventSetDigest(events, effectiveCutoff);

        List<Sample> orderedSamples = orderedSamples(observation, samples, effectiveCutoff,
                events, fills, bills, integrity);
        List<Gap> gaps = new ArrayList<>();
        long validMillis = 0L;
        int validIntervals = 0;
        int interruptions = 0;
        int restarts = 0;
        int faults = 0;
        List<Event> orderedEventList = orderedEvents(events);
        for (Event event : orderedEventList) {
            if (!relevantEvent(observation, event, effectiveCutoff)) continue;
            if ("SAMPLING_FAULT".equals(event.eventType())) faults++;
        }
        if (baseline != null) {
            if (baseline.frozenAt().isAfter(observation.startAt().plusMillis(maxGapMillis))) {
                gaps.add(new Gap(observation.startAt(), baseline.frozenAt(), "BASELINE_NOT_FROZEN_AT_START"));
            }
            if (!orderedSamples.isEmpty()) {
                Sample first = orderedSamples.getFirst();
                Instant firstEvidence = first.sampledAt().isAfter(baseline.frozenAt())
                        ? first.sampledAt() : baseline.frozenAt();
                if (firstEvidence.isAfter(observation.startAt().plusMillis(maxGapMillis))) {
                    gaps.add(new Gap(observation.startAt(), firstEvidence, "START_NOT_OBSERVED"));
                }
            }
        }
        for (int index = 1; index < orderedSamples.size(); index++) {
            Sample previous = orderedSamples.get(index - 1);
            Sample current = orderedSamples.get(index);
            long gapMillis = Duration.between(previous.sampledAt(), current.sampledAt()).toMillis();
            boolean running = "RUNNING".equals(previous.sessionStatus())
                    && "RUNNING".equals(current.sessionStatus());
            boolean eventsRunning = noStopOrFault(observation, orderedEventList,
                    previous.sampledAt(), current.sampledAt());
            boolean covered = ledgerCovers(observation, current)
                    && allFillScansComplete(orderedSamples, current.sampledAt())
                    && current.fillScanComplete();
            if (gapMillis > maxGapMillis) {
                gaps.add(new Gap(previous.sampledAt(), current.sampledAt(), "OBSERVATION_GAP"));
                if (running) interruptions++;
            } else if (running && covered && eventsRunning) {
                validMillis += gapMillis;
                validIntervals++;
            } else if (running && (!covered || !eventsRunning)) {
                gaps.add(new Gap(previous.sampledAt(), current.sampledAt(),
                        !covered ? "LEDGER_OR_FILL_NOT_COVERED" : "STOP_OR_FAULT_EVENT_IN_INTERVAL"));
            }
            if ("RUNNING".equals(previous.sessionStatus())
                    && !"RUNNING".equals(current.sessionStatus())) interruptions++;
            if (!"RUNNING".equals(previous.sessionStatus())
                    && "RUNNING".equals(current.sessionStatus())) restarts++;
        }
        for (Event event : orderedEventList) {
            if (!relevantEvent(observation, event, effectiveCutoff)
                    || event.occurredAt().isBefore(observation.startAt())
                    || event.occurredAt().isAfter(effectiveCutoff)) continue;
            if ("RUNNING".equals(event.sessionStatus())
                    && Set.of("RESTART_RECOVERY", "STATUS_CHANGED").contains(event.eventType())) {
                restarts++;
            }
            if (Set.of("STOPPED", "ERROR", "STOPPING", "SAMPLING_FAULT")
                    .contains(event.sessionStatus())
                    || "SAMPLING_FAULT".equals(event.eventType())) {
                interruptions++;
            }
        }
        if (!orderedSamples.isEmpty()) {
            Sample last = orderedSamples.getLast();
            if (Duration.between(last.sampledAt(), effectiveCutoff).toMillis() > maxGapMillis) {
                gaps.add(new Gap(last.sampledAt(), effectiveCutoff, "LATEST_SAMPLE_STALE"));
            }
        } else {
            gaps.add(new Gap(observation.startAt(), effectiveCutoff, "NO_OBSERVATION_SAMPLE"));
        }
        long requiredMillis = Duration.ofDays(observation.criteria().minDurationDays()).toMillis();
        boolean durationSatisfied = validMillis >= requiredMillis;
        RunHealth runHealth = runHealth(observation, currentSession, orderedSamples, effectiveCutoff,
                maxGapMillis);
        if (runHealth == RunHealth.HEALTHY && !orderedSamples.isEmpty()) {
            Instant latestSampleAt = orderedSamples.getLast().sampledAt();
            boolean blockedAfterSample = orderedEventList.stream()
                    .filter(event -> relevantEvent(observation, event, effectiveCutoff))
                    .filter(event -> !event.occurredAt().isBefore(latestSampleAt))
                    .anyMatch(event -> "SAMPLING_FAULT".equals(event.eventType())
                            || Set.of("STOPPED", "ERROR", "STOPPING", "RECOVERING", "STARTING")
                                    .contains(event.sessionStatus()));
            if (blockedAfterSample) runHealth = RunHealth.DEGRADED;
        }

        Map<String, Bill> seenBills = new LinkedHashMap<>();
        List<Bill> uniqueBills = new ArrayList<>();
        int duplicates = 0, real = 0, otherAccount = 0, preStartBills = 0, transfers = 0;
        int nonUsdt = 0, unclassified = 0;
        Map<String, Bill> tradeBills = new LinkedHashMap<>();
        Map<String, Bill> tradeBillsByFill = new HashMap<>();
        List<Bill> fundingBills = new ArrayList<>();
        for (Bill bill : bills) {
            if (bill == null) {
                integrity.add("NULL_BILL_RECORD");
                continue;
            }
            String identity = bill.environment() + "|" + bill.accountId() + "|" + bill.billId();
            Bill previousBill = seenBills.putIfAbsent(identity, bill);
            if (previousBill != null) {
                if (previousBill.equals(bill)) {
                    duplicates++;
                } else {
                    integrity.add("CONFLICTING_DUPLICATE_BILL:" + bill.billId());
                }
                continue;
            }
            uniqueBills.add(bill);
            if (!ENVIRONMENT.equals(bill.environment())) {
                if ("REAL".equals(bill.environment())) real++;
                continue;
            }
            if (!observation.accountId().equals(bill.accountId())) {
                otherAccount++;
                continue;
            }
            if (bill.ts().isBefore(observation.startAt())) {
                preStartBills++;
                continue;
            }
            if (bill.ts().isAfter(effectiveCutoff)) continue;
            if (!"USDT".equals(bill.ccy())) {
                nonUsdt++;
                integrity.add("NON_USDT_BILL_UNVERIFIED:" + bill.billId() + ":" + text(bill.ccy()));
                continue;
            }
            if (isTransfer(bill)) {
                if (bill.balanceChange() == null) {
                    integrity.add("TRANSFER_AMOUNT_MISSING:" + bill.billId());
                }
                transfers++;
                continue;
            }
            if (isFunding(bill)) {
                fundingBills.add(bill);
                continue;
            }
            if (!isTradeBill(bill)) {
                unclassified++;
                integrity.add("UNCLASSIFIED_BILL:" + bill.billId());
                continue;
            }
            if (bill.pnl() == null || bill.fee() == null || bill.balanceChange() == null) {
                integrity.add("TRADE_BILL_MISSING_AMOUNT:" + bill.billId());
                continue;
            }
            if (bill.balanceChange().compareTo(bill.pnl().add(bill.fee())) != 0) {
                integrity.add("TRADE_BILL_RECONCILIATION_MISMATCH:" + bill.billId());
                continue;
            }
            if (tradeBills.putIfAbsent(bill.billId(), bill) != null) {
                integrity.add("DUPLICATE_TRADE_BILL:" + bill.billId());
            }
            if (bill.fillId() != null && !bill.fillId().isBlank()
                    && tradeBillsByFill.putIfAbsent(bill.fillId(), bill) != null) {
                integrity.add("DUPLICATE_FILL_BILL_LINK:" + bill.fillId());
            }
        }

        Map<String, List<OrderLink>> byOrder = new HashMap<>();
        Map<String, List<OrderLink>> byClient = new HashMap<>();
        Map<String, OrderLink> linkByKey = new LinkedHashMap<>();
        for (OrderLink link : links) {
            if (link == null) continue;
            linkByKey.put(link.sessionId() + "|" + text(link.clientOrderId()), link);
            if (text(link.orderId()).length() > 0) {
                byOrder.computeIfAbsent(link.orderId(), ignored -> new ArrayList<>()).add(link);
            }
            if (text(link.clientOrderId()).length() > 0) {
                byClient.computeIfAbsent(link.clientOrderId(), ignored -> new ArrayList<>()).add(link);
            }
        }

        List<Fill> uniqueFills = new ArrayList<>();
        Map<String, Fill> seenFills = new LinkedHashMap<>();
        int fillDuplicates = 0, unverifiedOrders = 0, unverifiedFills = 0;
        int otherVersion = 0, otherInstance = 0, otherInstrument = 0, manual = 0;
        int preStartOrderFills = 0, missingBillCount = 0, ambiguousMatch = 0;
        Set<String> manualKeys = new LinkedHashSet<>();
        List<OwnedFill> ownedFills = new ArrayList<>();
        for (Fill fill : fills) {
            if (fill == null) {
                integrity.add("NULL_FILL_RECORD");
                continue;
            }
            String fillKey = fill.environment() + "|" + fill.accountId() + "|"
                    + fill.instId() + "|" + fill.exchangeTradeId();
            Fill previousFill = seenFills.putIfAbsent(fillKey, fill);
            if (previousFill != null) {
                if (previousFill.equals(fill)) {
                    fillDuplicates++;
                } else {
                    integrity.add("CONFLICTING_DUPLICATE_FILL:" + fill.exchangeTradeId());
                }
                continue;
            }
            uniqueFills.add(fill);
            if (!ENVIRONMENT.equals(fill.environment())) {
                if ("REAL".equals(fill.environment())) real++;
                continue;
            }
            if (!observation.accountId().equals(fill.accountId())) {
                otherAccount++;
                continue;
            }
            if (fill.fillAt().isBefore(observation.startAt())) continue;
            if (fill.fillAt().isAfter(effectiveCutoff)) continue;
            if (!"USDT".equals(fill.feeCurrency())) {
                nonUsdt++;
                integrity.add("NON_USDT_FILL_FEE_UNVERIFIED:" + fill.exchangeTradeId());
                continue;
            }
            if (!observation.instId().equals(fill.instId())) {
                otherInstrument++;
                continue;
            }
            Set<OrderLink> owners = new LinkedHashSet<>();
            if (text(fill.orderId()).length() > 0) {
                owners.addAll(byOrder.getOrDefault(fill.orderId(), List.of()));
            }
            if (text(fill.clientOrderId()).length() > 0) {
                owners.addAll(byClient.getOrDefault(fill.clientOrderId(), List.of()));
            }
            if (owners.isEmpty()) {
                manualKeys.add(manualKey(fill.orderId(), fill.clientOrderId(),
                        fill.exchangeTradeId()));
                continue;
            }
            if (owners.size() != 1) {
                ambiguousMatch++;
                integrity.add("AMBIGUOUS_ORDER_OWNER:" + fill.orderId());
                continue;
            }
            OrderLink owner = owners.iterator().next();
            if (!observation.sessionId().equals(owner.sessionId())) {
                otherInstance++;
                continue;
            }
            if (owner.lifecycleVersionId() == null || owner.lifecycleVersionId().isBlank()
                    || owner.strategyDigest() == null || owner.strategyDigest().isBlank()) {
                unverifiedOrders++;
                unverifiedFills++;
                integrity.add("ORDER_VERSION_UNVERIFIED:" + fill.orderId());
                continue;
            }
            if (!observation.lifecycleVersionId().equals(owner.lifecycleVersionId())) {
                otherVersion++;
                continue;
            }
            if (!observation.strategyDigest().equals(owner.strategyDigest())) {
                integrity.add("ORDER_STRATEGY_DIGEST_MISMATCH:" + fill.orderId());
                continue;
            }
            if (!observation.instId().equals(owner.instId())) {
                otherInstrument++;
                continue;
            }
            if (owner.createdAt().isBefore(observation.startAt())) {
                preStartOrderFills++;
                integrity.add("PRE_START_ORDER_FILLED_AFTER_START:" + fill.exchangeTradeId());
                continue;
            }
            Bill bill = null;
            if (!text(fill.billId()).isBlank()) bill = tradeBills.get(fill.billId());
            if (bill == null && !text(fill.exchangeTradeId()).isBlank()) {
                bill = tradeBillsByFill.get(fill.exchangeTradeId());
            }
            if (bill == null) {
                missingBillCount++;
                integrity.add("FILL_WITHOUT_TRADE_BILL:" + fill.exchangeTradeId());
                continue;
            }
            if (!fill.instId().equals(bill.instId())
                    || (!text(fill.orderId()).isBlank() && !fill.orderId().equals(text(bill.orderId())))
                    || (!text(fill.clientOrderId()).isBlank()
                        && !fill.clientOrderId().equals(text(bill.clientOrderId())))) {
                integrity.add("FILL_BILL_LINK_MISMATCH:" + fill.exchangeTradeId());
                continue;
            }
            if (bill.pnl() == null || bill.fee() == null
                    || bill.pnl().compareTo(fill.realizedPnl()) != 0
                    || bill.fee().compareTo(fill.fee()) != 0) {
                integrity.add("FILL_BILL_AMOUNT_MISMATCH:" + fill.exchangeTradeId());
                continue;
            }
            if (bill.size() != null && bill.size().compareTo(fill.size()) != 0) {
                integrity.add("FILL_BILL_SIZE_MISMATCH:" + fill.exchangeTradeId());
                continue;
            }
            String posSide = fill.posSide();
            if ("NET".equals(posSide) && owner.posSide() != null
                    && !owner.posSide().isBlank()) {
                posSide = owner.posSide().toUpperCase();
            }
            ownedFills.add(new OwnedFill(fill, bill, owner, posSide));
        }
        ownedFills.sort(Comparator.comparing(item -> item.fill().fillAt()));
        Set<String> usedBillIds = new LinkedHashSet<>();
        for (OwnedFill owned : ownedFills) usedBillIds.add(owned.bill().billId());
        int missingBills = 0;
        for (Bill bill : tradeBills.values()) {
            if (!usedBillIds.contains(bill.billId())) {
                Set<OrderLink> owners = new LinkedHashSet<>();
                if (!text(bill.orderId()).isBlank()) {
                    owners.addAll(byOrder.getOrDefault(bill.orderId(), List.of()));
                }
                if (!text(bill.clientOrderId()).isBlank()) {
                    owners.addAll(byClient.getOrDefault(bill.clientOrderId(), List.of()));
                }
                if (owners.isEmpty()) {
                    String key = manualKey(bill.orderId(), bill.clientOrderId(), bill.billId());
                    if (!manualKeys.contains(key)) {
                        manualKeys.add(key);
                    }
                    continue;
                }
                if (owners.size() > 1) {
                    ambiguousMatch++;
                    integrity.add("AMBIGUOUS_ORDER_OWNER:" + bill.orderId());
                    continue;
                }
                OrderLink owner = owners.iterator().next();
                if (!observation.sessionId().equals(owner.sessionId())) {
                    otherInstance++;
                    continue;
                }
                if (owner.lifecycleVersionId() == null || owner.lifecycleVersionId().isBlank()
                        || owner.strategyDigest() == null || owner.strategyDigest().isBlank()) {
                    unverifiedOrders++;
                    integrity.add("ORDER_VERSION_UNVERIFIED:" + bill.orderId());
                    continue;
                }
                if (!observation.lifecycleVersionId().equals(owner.lifecycleVersionId())) {
                    otherVersion++;
                    continue;
                }
                if (!observation.instId().equals(bill.instId())) {
                    otherInstrument++;
                    continue;
                }
                missingBills++;
                integrity.add("TRADE_BILL_WITHOUT_UNIQUE_FILL:" + bill.billId());
            }
        }
        manual = manualKeys.size();

        PositionBook book = new PositionBook(observation, baseline, integrity, warnings);
        List<MatchedFill> matchedFills = new ArrayList<>();
        List<RoundTrip> completedTrips = new ArrayList<>();
        List<Trip> trips = new ArrayList<>();
        int opening = 0, closing = 0, reverse = 0;
        BigDecimal prestartPnl = BigDecimal.ZERO;
        for (OwnedFill owned : ownedFills) {
            Fill fill = owned.fill();
            boolean explicitClose = owned.owner().reduceOnly()
                    || "CLOSE".equalsIgnoreCase(text(owned.owner().offset()));
            BigDecimal closeQty = book.closeQuantity(owned.posSide(), fill.side(), fill.size(),
                    explicitClose);
            BigDecimal openQty = fill.size().subtract(closeQty);
            if (closeQty.signum() > 0) {
                closing++;
                Trip trip = book.activeTrip(fill.instId(), owned.posSide());
                if (trip == null) {
                    prestartPnl = prestartPnl.add(owned.bill().pnl()).add(owned.bill().fee());
                    book.consumeBaseline(owned.posSide(), fill.instId(), closeQty, integrity);
                    matchedFills.add(matched(owned, "PRESTART_CLOSE", null));
                } else {
                    trip.addClose(owned, closeQty);
                    matchedFills.add(matched(owned, "CLOSE", trip.id));
                    book.consumeTrip(owned.posSide(), fill.instId(), closeQty);
                    if (trip.isComplete()) {
                        completedTrips.add(trip.snapshot());
                        book.clearTrip(owned.posSide(), fill.instId());
                    }
                }
            }
            if (openQty.signum() > 0) {
                opening++;
                if (closeQty.signum() > 0) {
                    reverse++;
                    integrity.add("REVERSE_FILL_COST_UNALLOCATABLE:" + fill.exchangeTradeId());
                    matchedFills.add(matched(owned, "REVERSE_OPEN", null));
                } else {
                    if (owned.bill().pnl().signum() != 0) {
                        integrity.add("OPEN_FILL_REALIZED_PNL_REQUIRES_HISTORY:"
                                + fill.exchangeTradeId());
                    }
                    Trip trip = book.activeTrip(fill.instId(), owned.posSide());
                    if (trip == null) {
                        trip = book.openTrip(fill.instId(), owned.posSide(), fill.side(), fill.fillAt());
                        trips.add(trip);
                    }
                    trip.addOpen(owned, openQty);
                    matchedFills.add(matched(owned, "OPEN", trip.id));
                    book.addTripQuantity(owned.posSide(), fill.instId(), openQty);
                }
            }
            if (closeQty.signum() == 0 && openQty.signum() == 0) {
                integrity.add("ZERO_QUANTITY_FILL:" + fill.exchangeTradeId());
            }
        }
        for (Trip trip : trips) {
            if (!trip.completed) {
                completedTrips.add(trip.snapshot());
            }
        }
        completedTrips.sort(Comparator.comparing(RoundTrip::openedAt));

        int fundingAttributed = 0, fundingUnattributed = 0;
        BigDecimal fundingPnl = BigDecimal.ZERO;
        BigDecimal fundingExcluded = BigDecimal.ZERO;
        for (Bill bill : fundingBills) {
            if (bill.pnl() == null || bill.fee() == null || bill.balanceChange() == null) {
                fundingUnattributed++;
                integrity.add("FUNDING_KEY_AMOUNT_MISSING:" + bill.billId());
                continue;
            }
            if (bill.balanceChange().compareTo(bill.pnl().add(bill.fee())) != 0) {
                fundingUnattributed++;
                integrity.add("FUNDING_RECONCILIATION_MISMATCH:" + bill.billId());
                continue;
            }
            List<Trip> active = trips.stream()
                    .filter(trip -> bill.instId().equals(trip.instId))
                    .filter(trip -> !trip.openedAt.isAfter(bill.ts()))
                    .filter(trip -> trip.closedAt == null || trip.closedAt.isAfter(bill.ts()))
                    .toList();
            boolean external = hasExternalActivity(observation, links, bill.instId(), bill.ts(),
                    otherInstance, manual + unverifiedFills);
            boolean baselinePosition = baseline != null && baseline.positions().stream()
                    .anyMatch(position -> bill.instId().equals(position.instId())
                            && position.quantity().signum() != 0);
            if (active.size() == 1 && !external && !baselinePosition) {
                fundingAttributed++;
                fundingPnl = fundingPnl.add(bill.pnl());
                active.getFirst().addFunding(bill.pnl());
            } else {
                fundingUnattributed++;
                fundingExcluded = fundingExcluded.add(bill.pnl());
                String reason = bill.instId().isBlank() ? "INSTRUMENT_MISSING"
                        : baselinePosition ? "BASELINE_POSITION_ORIGIN_UNVERIFIED"
                        : external ? "OTHER_ACTIVITY_ON_INSTRUMENT"
                        : active.isEmpty() ? "NO_MANAGED_POSITION"
                        : "MULTIPLE_MANAGED_POSITIONS";
                integrity.add("FUNDING_ATTRIBUTION_UNVERIFIED:" + bill.billId() + ":" + reason);
            }
        }
        List<RoundTrip> finalTrips = new ArrayList<>();
        for (Trip trip : trips) finalTrips.add(trip.snapshot());
        finalTrips.sort(Comparator.comparing(RoundTrip::openedAt));

        BigDecimal gross = BigDecimal.ZERO;
        BigDecimal fees = BigDecimal.ZERO;
        BigDecimal cumulative = BigDecimal.ZERO;
        BigDecimal peak = BigDecimal.ZERO;
        BigDecimal drawdown = BigDecimal.ZERO;
        for (MatchedFill fill : matchedFills) {
            if ("PRESTART_CLOSE".equals(fill.executionKind())) continue;
            if (!"OPEN".equals(fill.executionKind())) gross = gross.add(fill.pnl());
            fees = fees.add(fill.fee());
            BigDecimal cash = fill.pnl().add(fill.fee());
            cumulative = cumulative.add(cash);
            if (cumulative.compareTo(peak) > 0) peak = cumulative;
            BigDecimal currentDrawdown = peak.subtract(cumulative);
            if (currentDrawdown.compareTo(drawdown) > 0) drawdown = currentDrawdown;
        }
        BigDecimal totalFunding = finalTrips.stream().map(RoundTrip::funding)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal totalNet = gross.add(fees).add(totalFunding);
        BigDecimal tradingCosts = fees.negate();
        int closed = (int) finalTrips.stream().filter(trip -> "CLOSED".equals(trip.status())).count();
        boolean sampleSatisfied = closed >= observation.criteria().minClosedTrades();
        List<String> passFailures = new ArrayList<>();
        if (!durationSatisfied) passFailures.add("VALID_OBSERVATION_DURATION_BELOW_MINIMUM");
        if (!sampleSatisfied) passFailures.add("CLOSED_TRADES_BELOW_MINIMUM");
        if (totalNet.compareTo(observation.criteria().minNetProfitUsdt()) < 0) {
            passFailures.add("NET_AFTER_COST_BELOW_MINIMUM");
        }
        if (tradingCosts.compareTo(observation.criteria().maxTradingCostUsdt()) > 0) {
            passFailures.add("TRADING_COSTS_ABOVE_MAXIMUM");
        }
        if (drawdown.compareTo(observation.criteria().maxRealizedDrawdownUsdt()) > 0) {
            passFailures.add("REALIZED_DRAWDOWN_ABOVE_MAXIMUM");
        }
        if (fundingUnattributed > 0) passFailures.add("FUNDING_ATTRIBUTION_UNVERIFIED");

        boolean windowReady = baseline != null && durationSatisfied
                && gaps.stream().noneMatch(gap -> Set.of("OBSERVATION_GAP", "LEDGER_OR_FILL_NOT_COVERED",
                "LATEST_SAMPLE_STALE", "START_NOT_OBSERVED").contains(gap.reason()));
        Verdict verdict;
        if (effectiveCutoff.isBefore(observation.startAt())) {
            verdict = Verdict.OBSERVING;
        } else if (!integrity.isEmpty()) {
            verdict = Verdict.FAILED;
        } else if (!durationSatisfied) {
            verdict = runHealth == RunHealth.HEALTHY && !orderedSamples.isEmpty()
                    ? Verdict.RUNNING_HEALTHY : Verdict.OBSERVING;
        } else if (!sampleSatisfied) {
            verdict = Verdict.INSUFFICIENT_SAMPLE;
        } else if (!passFailures.isEmpty()) {
            verdict = Verdict.FAILED;
        } else {
            verdict = Verdict.PASSED;
        }
        boolean currentPassBlockedByStale = durationSatisfied && integrity.isEmpty()
                && runHealth != RunHealth.HEALTHY;
        boolean passed = verdict == Verdict.PASSED && integrity.isEmpty() && durationSatisfied
                && sampleSatisfied && passFailures.isEmpty() && runHealth == RunHealth.HEALTHY;
        Instant requiredEnd = observation.startAt().plus(Duration.ofDays(
                observation.criteria().minDurationDays()));
        String baselineDigest = baseline == null ? sha256("BASELINE_MISSING")
                : baseline.sourceDigest();
        String source = sourceDigest(observation, baseline, effectiveCutoff, orderDigest,
                fillDigest, billDigest, eventDigest);
        return new Result(verdict, runHealth, now, requiredEnd, effectiveCutoff, durationSatisfied,
                sampleSatisfied, passed, windowReady, currentPassBlockedByStale,
                validMillis / 1_000L, requiredMillis / 1_000L, validIntervals, interruptions,
                restarts, faults, (int) orderedEventList.stream()
                        .filter(event -> relevantEvent(observation, event, effectiveCutoff)).count(),
                matchedFills.size(), opening, closing, closed, gross, fees, totalFunding,
                tradingCosts, totalNet, drawdown, preStartBills + preStartOrderFills,
                baseline == null ? 0 : baseline.positions().size(),
                (int) matchedFills.stream().filter(fill -> "PRESTART_CLOSE".equals(fill.executionKind())).count(),
                manual, otherVersion, otherInstance, otherInstrument, real, otherAccount, transfers,
                duplicates + fillDuplicates, ambiguousMatch, 0, unclassified, unverifiedOrders,
                unverifiedFills, missingBills, missingBillCount, reverse, nonUsdt, fundingAttributed,
                fundingUnattributed, fundingExcluded, prestartPnl, versionChanged, orderDigest,
                fillDigest, billDigest, eventDigest, baselineDigest, source,
                List.copyOf(integrity), List.copyOf(passFailures), List.copyOf(warnings),
                List.copyOf(matchedFills), List.copyOf(finalTrips), List.copyOf(orderedSamples),
                List.copyOf(gaps));
    }

    private static boolean hasExternalActivity(Observation observation, List<OrderLink> links,
                                               String instId, Instant through, int otherInstance,
                                               int manualOrUnverified) {
        if (otherInstance > 0 || manualOrUnverified > 0) return true;
        return links.stream().filter(link -> link != null)
                .filter(link -> instId != null && instId.equals(link.instId()))
                .filter(link -> !link.createdAt().isAfter(through))
                .anyMatch(link -> !observation.sessionId().equals(link.sessionId()));
    }

    private static MatchedFill matched(OwnedFill owned, String kind, String roundTripId) {
        Fill fill = owned.fill();
        Bill bill = owned.bill();
        return new MatchedFill(fill.exchangeTradeId(), bill.billId(), fill.orderId(),
                fill.clientOrderId(), fill.instId(), fill.side(), owned.posSide(), fill.fillAt(),
                kind, roundTripId, fill.size(), bill.pnl(), bill.fee(),
                bill.pnl().add(bill.fee()));
    }

    private static String manualKey(String orderId, String clientOrderId, String fallback) {
        if (!text(orderId).isBlank()) return "order:" + orderId;
        if (!text(clientOrderId).isBlank()) return "client:" + clientOrderId;
        return "fallback:" + text(fallback);
    }

    private static List<Sample> orderedSamples(Observation observation, List<Sample> samples,
                                               Instant cutoff, List<Event> events,
                                               List<Fill> fills, List<Bill> bills,
                                               Set<String> integrity) {
        List<Sample> ordered = new ArrayList<>();
        Instant previous = null;
        for (Sample sample : samples) {
            if (sample == null || sample.sampledAt() == null) {
                integrity.add("INVALID_SAMPLE");
                continue;
            }
            if (sample.sampledAt().isBefore(observation.startAt())) {
                integrity.add("SAMPLE_BEFORE_START");
                continue;
            }
            if (sample.sampledAt().isAfter(cutoff)) continue;
            if (previous != null && !sample.sampledAt().isAfter(previous)) {
                integrity.add("SAMPLE_ORDER_OR_DUPLICATE_INVALID");
                continue;
            }
            String expected = sampleEvidenceDigest(observation.observationId(), sample.sampledAt(),
                    sample.samplingKey(), sample.sessionStatus(), sample.sessionUpdatedAt(),
                    sample.ledgerStatus(), sample.ledgerCoveredFrom(), sample.ledgerCoveredTo(),
                    sample.lifecycleVersionId(), sample.baselineFrozenAt(), sample.eventCount(),
                    sample.eventDigest(), sample.fillCount(), sample.fillDigest(), sample.billCount(),
                    sample.billDigest(), sample.fillScanComplete(), sample.evidenceModelVersion());
            if (!expected.equals(sample.evidenceDigest())) {
                integrity.add("SAMPLE_EVIDENCE_DIGEST_MISMATCH");
            }
            if (!EVIDENCE_MODEL_VERSION.equals(sample.evidenceModelVersion())) {
                integrity.add("LEGACY_SAMPLE_MODEL_UNVERIFIED");
            }
            if (!observation.lifecycleVersionId().equals(sample.lifecycleVersionId())) {
                integrity.add("SAMPLE_VERSION_MISMATCH");
            }
            if (observation.baseline() != null
                    && (sample.baselineFrozenAt() == null
                        || !sample.baselineFrozenAt().equals(observation.baseline().frozenAt()))) {
                integrity.add("SAMPLE_BASELINE_MISMATCH");
            }
            if (sample.fillCount() != countFills(fills, sample.sampledAt())) {
                integrity.add("SAMPLE_FILL_COUNT_MISMATCH");
            }
            if (!fillSetDigest(fills, sample.sampledAt()).equals(sample.fillDigest())) {
                integrity.add("LATE_OR_TAMPERED_FILL_EVIDENCE:" + sample.sampledAt());
            }
            if (sample.billCount() != countBills(bills, sample.sampledAt())) {
                integrity.add("SAMPLE_BILL_COUNT_MISMATCH");
            }
            if (!billSetDigest(bills, sample.sampledAt()).equals(sample.billDigest())) {
                integrity.add("LATE_OR_TAMPERED_BILL_EVIDENCE:" + sample.sampledAt());
            }
            List<Event> relevant = events.stream()
                    .filter(event -> relevantEvent(observation, event, sample.sampledAt())).toList();
            if (sample.eventCount() != relevant.size()) {
                integrity.add("SAMPLE_EVENT_COUNT_MISMATCH");
            }
            if (!eventSetDigest(events, sample.sampledAt()).equals(sample.eventDigest())) {
                integrity.add("LATE_OR_TAMPERED_EVENT_EVIDENCE:" + sample.sampledAt());
            }
            ordered.add(sample);
            previous = sample.sampledAt();
        }
        return ordered;
    }

    private static int countFills(List<Fill> fills, Instant through) {
        return (int) fills.stream().filter(fill -> !fill.fillAt().isAfter(through)).count();
    }

    private static int countBills(List<Bill> bills, Instant through) {
        return (int) bills.stream().filter(bill -> !bill.ts().isAfter(through)).count();
    }

    private static boolean allFillScansComplete(List<Sample> samples, Instant through) {
        return samples.stream().filter(sample -> !sample.sampledAt().isAfter(through))
                .allMatch(Sample::fillScanComplete);
    }

    private static boolean ledgerCovers(Observation observation, Sample sample) {
        return "COMPLETE".equals(sample.ledgerStatus())
                && sample.ledgerCoveredFrom() != null && sample.ledgerCoveredTo() != null
                && !sample.ledgerCoveredFrom().isAfter(observation.startAt())
                && !sample.ledgerCoveredTo().isBefore(sample.sampledAt());
    }

    private static boolean noStopOrFault(Observation observation, List<Event> events,
                                         Instant from, Instant to) {
        return events.stream().filter(event -> relevantEvent(observation, event, to))
                .filter(event -> event.occurredAt().isAfter(from))
                .filter(event -> !event.occurredAt().isAfter(to))
                .noneMatch(event -> "SAMPLING_FAULT".equals(event.eventType())
                        || Set.of("STOPPED", "ERROR", "STOPPING", "RECOVERING", "STARTING")
                                .contains(event.sessionStatus()));
    }

    private static boolean relevantEvent(Observation observation, Event event, Instant through) {
        if (event == null || event.occurredAt() == null || event.occurredAt().isAfter(through)) return false;
        if (event.observationId() != null && !event.observationId().isBlank()) {
            return observation.observationId().equals(event.observationId());
        }
        return observation.sessionId().equals(event.sessionId())
                && !event.occurredAt().isBefore(observation.startAt());
    }

    private static List<Event> orderedEvents(List<Event> events) {
        return events.stream().filter(event -> event != null && event.occurredAt() != null)
                .sorted(Comparator.comparing(Event::occurredAt).thenComparing(Event::eventType)
                        .thenComparing(Event::sessionId))
                .toList();
    }

    private static RunHealth runHealth(Observation observation, SessionState current,
                                       List<Sample> samples, Instant now, long maxGapMillis) {
        if (now.isBefore(observation.startAt())) return RunHealth.NOT_STARTED;
        String status = text(current.status());
        if (Set.of("STOPPED", "ERROR").contains(status)) return RunHealth.STOPPED;
        if (Set.of("RECOVERING", "STARTING", "STOPPING", "FLATTENING").contains(status)) {
            return RunHealth.DEGRADED;
        }
        if (!"RUNNING".equals(status) || samples.isEmpty()) return RunHealth.UNKNOWN;
        Sample latest = samples.getLast();
        if (!"RUNNING".equals(latest.sessionStatus())) return RunHealth.DEGRADED;
        if (!"COMPLETE".equals(latest.ledgerStatus()) || !latest.fillScanComplete()) {
            return RunHealth.DEGRADED;
        }
        long age = Duration.between(latest.sampledAt(), now).toMillis();
        return age >= 0 && age <= maxGapMillis ? RunHealth.HEALTHY : RunHealth.STALE;
    }

    private static String orderDigest(List<OrderLink> links, String sessionId, Instant through) {
        StringBuilder canonical = new StringBuilder("V12-FORWARD-ORDERS-2");
        links.stream().filter(link -> link != null && sessionId.equals(link.sessionId()))
                .filter(link -> !link.createdAt().isAfter(through))
                .sorted(Comparator.comparing(OrderLink::createdAt)
                        .thenComparing(link -> text(link.clientOrderId())))
                .forEach(link -> canonical.append('\u001e')
                        .append(text(link.orderId())).append('\u001f')
                        .append(text(link.clientOrderId())).append('\u001f')
                        .append(text(link.lifecycleVersionId())).append('\u001f')
                        .append(text(link.strategyDigest())).append('\u001f')
                        .append(text(link.instId())).append('\u001f')
                        .append(instant(link.createdAt())));
        return sha256(canonical.toString());
    }

    private static boolean isTradeBill(Bill bill) {
        return "2".equals(bill.type()) && Set.of("3", "4", "5", "6").contains(text(bill.subType()));
    }

    private static boolean isFunding(Bill bill) {
        return "8".equals(bill.type()) || Set.of("173", "174").contains(text(bill.subType()));
    }

    private static boolean isTransfer(Bill bill) {
        return "1".equals(bill.type()) && Set.of("11", "12").contains(text(bill.subType()));
    }

    private record OwnedFill(Fill fill, Bill bill, OrderLink owner, String posSide) { }

    private static final class Trip {
        final String id;
        final String instId;
        final String direction;
        final Instant openedAt;
        Instant closedAt;
        BigDecimal openQuantity = BigDecimal.ZERO;
        BigDecimal closedQuantity = BigDecimal.ZERO;
        int openFillCount;
        int closeFillCount;
        BigDecimal grossPnl = BigDecimal.ZERO;
        BigDecimal fees = BigDecimal.ZERO;
        BigDecimal funding = BigDecimal.ZERO;
        boolean completed;
        final List<String> fillIds = new ArrayList<>();
        final List<String> billIds = new ArrayList<>();

        Trip(String id, String instId, String direction, Instant openedAt) {
            this.id = id;
            this.instId = instId;
            this.direction = direction;
            this.openedAt = openedAt;
        }

        void addOpen(OwnedFill owned, BigDecimal quantity) {
            openQuantity = openQuantity.add(quantity);
            openFillCount++;
            fees = fees.add(owned.bill().fee());
            if (!fillIds.contains(owned.fill().exchangeTradeId())) {
                fillIds.add(owned.fill().exchangeTradeId());
            }
            if (!billIds.contains(owned.bill().billId())) billIds.add(owned.bill().billId());
        }

        void addClose(OwnedFill owned, BigDecimal quantity) {
            closedQuantity = closedQuantity.add(quantity);
            closeFillCount++;
            grossPnl = grossPnl.add(owned.bill().pnl());
            fees = fees.add(owned.bill().fee());
            if (!fillIds.contains(owned.fill().exchangeTradeId())) {
                fillIds.add(owned.fill().exchangeTradeId());
            }
            if (!billIds.contains(owned.bill().billId())) billIds.add(owned.bill().billId());
            if (closedQuantity.compareTo(openQuantity) >= 0) {
                completed = true;
                closedAt = owned.fill().fillAt();
            }
        }

        void addFunding(BigDecimal amount) {
            funding = funding.add(amount);
        }

        boolean isComplete() {
            return completed || (closedQuantity.compareTo(openQuantity) == 0
                    && closedQuantity.signum() > 0);
        }

        RoundTrip snapshot() {
            String status = isComplete() ? "CLOSED" : closedQuantity.signum() == 0
                    ? "OPEN" : "PARTIALLY_CLOSED";
            return new RoundTrip(id, instId, direction, openedAt, closedAt, openQuantity,
                    closedQuantity, openFillCount, closeFillCount, grossPnl, fees, funding,
                    grossPnl.add(fees).add(funding), status, List.copyOf(fillIds),
                    List.copyOf(billIds));
        }
    }

    private static final class PositionBook {
        private final Observation observation;
        private final Baseline baseline;
        private final Set<String> integrity;
        private final Set<String> warnings;
        private final Map<String, BigDecimal> quantity = new LinkedHashMap<>();
        private final Map<String, BigDecimal> baselineQuantity = new LinkedHashMap<>();
        private final Map<String, Trip> active = new LinkedHashMap<>();
        private int sequence;

        PositionBook(Observation observation, Baseline baseline, Set<String> integrity,
                     Set<String> warnings) {
            this.observation = observation;
            this.baseline = baseline;
            this.integrity = integrity;
            this.warnings = warnings;
            if (baseline != null) {
                for (Position position : baseline.positions()) {
                    String key = key(position.posSide(), position.instId());
                    BigDecimal signed = "SHORT".equals(position.posSide())
                            ? position.quantity().negate() : position.quantity();
                    quantity.merge(key, signed, BigDecimal::add);
                    baselineQuantity.merge(key, position.quantity().abs(), BigDecimal::add);
                }
            }
        }

        BigDecimal closeQuantity(String posSide, String side, BigDecimal size,
                                 boolean explicitClose) {
            if (explicitClose) return size;
            String normalized = "NET".equals(posSide) ? "NET" : posSide;
            BigDecimal current = quantity.getOrDefault(key(normalized, observation.instId()),
                    BigDecimal.ZERO);
            if (current.signum() == 0) return BigDecimal.ZERO;
            boolean buy = "BUY".equals(side);
            if ("NET".equals(normalized)) {
                boolean sameDirection = current.signum() > 0 ? buy : !buy;
                return sameDirection ? BigDecimal.ZERO : size.min(current.abs());
            }
            boolean longSide = "LONG".equals(normalized);
            boolean opens = longSide == buy;
            return opens ? BigDecimal.ZERO : size.min(current.abs());
        }

        Trip activeTrip(String instId, String posSide) {
            return active.get(key(posSide, instId));
        }

        Trip openTrip(String instId, String posSide, String side, Instant at) {
            String direction = "NET".equals(posSide)
                    ? ("BUY".equals(side) ? "LONG" : "SHORT") : posSide;
            String id = sha256("V12-FORWARD-TRIP-2\u001f" + observation.observationId()
                    + "\u001f" + observation.lifecycleVersionId() + "\u001f" + instId
                    + "\u001f" + posSide + "\u001f" + at + "\u001f" + sequence++);
            Trip trip = new Trip(id, instId, direction, at);
            active.put(key(posSide, instId), trip);
            if (baselineQuantity.getOrDefault(key(posSide, instId), BigDecimal.ZERO).signum() != 0) {
                integrity.add("BASELINE_MANAGED_POSITION_OVERLAP:" + instId);
            }
            return trip;
        }

        void addTripQuantity(String posSide, String instId, BigDecimal amount) {
            String key = key(posSide, instId);
            BigDecimal current = quantity.getOrDefault(key, BigDecimal.ZERO);
            Trip trip = active.get(key);
            BigDecimal delta = "NET".equals(posSide) && trip != null && "SHORT".equals(trip.direction)
                    ? amount.negate() : amount;
            quantity.put(key, current.add(delta));
        }

        void consumeTrip(String posSide, String instId, BigDecimal amount) {
            String key = key(posSide, instId);
            BigDecimal current = quantity.getOrDefault(key, BigDecimal.ZERO);
            Trip trip = active.get(key);
            BigDecimal remaining = trip == null ? BigDecimal.ZERO
                    : trip.openQuantity.subtract(trip.closedQuantity);
            if (trip != null
                    && baselineQuantity.getOrDefault(key, BigDecimal.ZERO).signum() != 0
                    && amount.compareTo(remaining) > 0) {
                integrity.add("BASELINE_MANAGED_POSITION_OVERLAP:" + instId);
            }
            BigDecimal delta = "NET".equals(posSide) && trip != null && "SHORT".equals(trip.direction)
                    ? amount : amount.negate();
            quantity.put(key, current.add(delta));
        }

        void clearTrip(String posSide, String instId) {
            active.remove(key(posSide, instId));
        }

        void consumeBaseline(String posSide, String instId, BigDecimal amount, Set<String> integrity) {
            String key = key(posSide, instId);
            BigDecimal current = quantity.getOrDefault(key, BigDecimal.ZERO);
            if (amount.compareTo(current.abs()) > 0) {
                integrity.add("CLOSE_WITHOUT_MANAGED_OPEN:" + instId);
            }
            BigDecimal next = "NET".equals(posSide) && current.signum() < 0
                    ? current.add(amount) : current.subtract(amount);
            quantity.put(key, next);
            baselineQuantity.computeIfPresent(key, (ignored, value) ->
                    value.subtract(amount).max(BigDecimal.ZERO));
        }

        private String key(String posSide, String instId) {
            return ("NET".equals(posSide) ? "NET" : posSide) + "|" + instId;
        }
    }

    private static BigDecimal finite(BigDecimal value, String name) {
        if (value == null) throw new IllegalArgumentException(name + "不能为空。");
        return value;
    }

    private static String requiredText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + "不能为空。");
        }
        return value;
    }

    private static String requiredDigest(String value, String name) {
        String result = requiredText(value, name);
        if (!result.matches("[0-9a-f]{64}")) throw new IllegalArgumentException(name + "必须为 SHA-256。");
        return result;
    }

    private static <T> T requiredValue(T value, String name) {
        if (value == null) throw new IllegalArgumentException(name + "不能为空。");
        return value;
    }

    private static Instant requiredInstant(Instant value, String name) {
        if (value == null) throw new IllegalArgumentException(name + "不能为空。");
        return value;
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }

    private static String instant(Instant value) {
        return value == null ? "" : value.toString();
    }

    private static String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    private static String plainOrEmpty(BigDecimal value) {
        return value == null ? "" : plain(value);
    }
}
