package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Item 20 read model over item 17's margin snapshots and item 18's persisted net-income ledger.
 * Both sides must cover the exact same window; otherwise the interval efficiency is withheld.
 */
final class QuantCapitalEfficiencyService {
    private static final long DEFAULT_WINDOW_MILLIS = Duration.ofDays(7).toMillis();

    private final QuantEquitySnapshotSource source;
    private final QuantEquitySnapshotRepository snapshots;
    private final QuantEquitySnapshotProperties snapshotProperties;
    private final QuantIncomeCalendarStore ledger;
    private final QuantCapitalEfficiencyProperties properties;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final OkxTradingEnvironment environment;

    QuantCapitalEfficiencyService(
            QuantEquitySnapshotSource source,
            QuantEquitySnapshotRepository snapshots,
            QuantEquitySnapshotProperties snapshotProperties,
            QuantIncomeCalendarStore ledger,
            QuantCapitalEfficiencyProperties properties,
            ObjectMapper mapper,
            Clock clock) {
        this.source = source;
        this.snapshots = snapshots;
        this.snapshotProperties = snapshotProperties;
        this.ledger = ledger;
        this.properties = properties;
        this.mapper = mapper;
        this.clock = clock;
        this.environment = source.environment();
    }

    public JsonNode report(String fromText, String toText) {
        Instant generatedAt = clock.instant();
        Instant requestedTo = parseInstant(toText, generatedAt, "to");
        boolean explicitTo = toText != null && !toText.isBlank();
        Instant requestedFrom = fromText == null || fromText.isBlank()
                ? null : parseInstant(fromText, generatedAt, "from");
        if (requestedFrom != null && !requestedFrom.isBefore(requestedTo)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "资本使用效率开始时间必须早于结束时间。");
        }
        if (requestedFrom != null
                && Duration.between(requestedFrom, requestedTo).compareTo(
                Duration.ofDays(properties.getMaxQueryDays())) > 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "资本使用效率查询范围不能超过 " + properties.getMaxQueryDays() + " 天。");
        }
        if (!properties.isReadEnabled()) {
            return emptyReport(requestedFrom, requestedTo, generatedAt, false, null,
                    "资本使用效率读取开关未启用；原收益页保持可用。", "CAPITAL_EFFICIENCY_DISABLED");
        }

        long credentialVersion = source.credentialVersion();
        String accountId = validAccountId(source.accountId());
        if (accountId == null) {
            return emptyReport(requestedFrom, requestedTo, generatedAt, true, null,
                    "尚未取得可验证的稳定账户标识；保证金占用与同期净收益范围无法对齐，未计算效率。",
                    "ACCOUNT_ID_UNAVAILABLE");
        }

        long bucketMs = snapshotProperties.getBucketSeconds() * 1_000L;
        long maxGapMs = properties.getMaxGapSeconds() * 1_000L;
        long maxDataLagMs = properties.getMaxDataLagSeconds() * 1_000L;
        long requestedToMs = requestedTo.toEpochMilli();
        QuantIncomeCalendarStore.SyncState ledgerState = ledger.state(accountId);
        boolean committedLedger = ledgerState != null
                && ledgerState.coveredFrom() != null && ledgerState.coveredTo() != null
                && ledgerState.coveredFrom() < ledgerState.coveredTo()
                && ledgerState.lastSuccessAt() != null;
        Long ledgerCutoff = committedLedger ? ledgerState.coveredTo() : null;
        List<QuantEquitySnapshotRepository.Row> candidates = snapshots.range(
                environment, accountId,
                bucketFloor(requestedToMs - Duration.ofDays(properties.getMaxQueryDays()).toMillis()
                        - bucketMs - maxGapMs, bucketMs),
                bucketFloor(requestedToMs, bucketMs) + bucketMs);
        QuantEquitySnapshotRepository.Row latest = candidates.stream()
                .filter(row -> row.sampledAtMs() <= requestedToMs)
                .max(Comparator.comparingLong(QuantEquitySnapshotRepository.Row::sampledAtMs))
                .orElse(null);
        long commonUpper = requestedToMs;
        if (!explicitTo && ledgerCutoff != null && ledgerCutoff < commonUpper
                && commonUpper - ledgerCutoff <= maxDataLagMs) {
            commonUpper = ledgerCutoff;
        }
        final long snapshotUpper = commonUpper;
        QuantEquitySnapshotRepository.Row commonLatest = candidates.stream()
                .filter(row -> row.sampledAtMs() <= snapshotUpper)
                .max(Comparator.comparingLong(QuantEquitySnapshotRepository.Row::sampledAtMs))
                .orElse(null);

        long analysisToMs;
        if (explicitTo) {
            analysisToMs = requestedToMs;
        } else if (commonLatest != null
                && requestedToMs - commonLatest.sampledAtMs() <= maxDataLagMs) {
            analysisToMs = commonLatest.sampledAtMs();
        } else if (latest != null && requestedToMs - latest.sampledAtMs() <= maxGapMs) {
            analysisToMs = latest.sampledAtMs();
        } else {
            analysisToMs = requestedToMs;
        }
        long analysisFromMs = requestedFrom != null
                ? requestedFrom.toEpochMilli() : analysisToMs - DEFAULT_WINDOW_MILLIS;
        if (analysisFromMs >= analysisToMs) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "资本使用效率分析窗口为空。");
        }
        if (analysisToMs - analysisFromMs
                > Duration.ofDays(properties.getMaxQueryDays()).toMillis()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "资本使用效率分析窗口超过 " + properties.getMaxQueryDays() + " 天。");
        }

        List<QuantEquitySnapshotRepository.Row> rows = snapshots.range(
                environment, accountId,
                bucketFloor(analysisFromMs - maxGapMs - bucketMs, bucketMs),
                bucketFloor(analysisToMs, bucketMs) + bucketMs);
        List<QuantCapitalEfficiency.Snapshot> observations = new ArrayList<>();
        for (QuantEquitySnapshotRepository.Row row : rows) {
            if (row.sampledAtMs() > analysisToMs
                    || row.sampledAtMs() < analysisFromMs - maxGapMs) continue;
            observations.add(new QuantCapitalEfficiency.Snapshot(
                    row.bucketStartMs(), row.sampledAtMs(), row.environment(), row.accountId(),
                    row.currency(), row.marginUsedUsdt(), row.marginComplete()));
        }
        QuantCapitalEfficiency.NetIncome netIncome = QuantPersistedNetIncome.read(
                ledger, ledgerState, accountId, environment.name(), analysisFromMs, analysisToMs);
        if (!identityMatches(accountId, credentialVersion)) {
            return emptyReport(requestedFrom, requestedTo, generatedAt, true, null,
                    "查询期间账户身份或凭证版本发生变化；保证金快照与净收益流水不能确认属于同一账户，未计算效率。",
                    "ACCOUNT_IDENTITY_CHANGED");
        }
        QuantCapitalEfficiency.Result result = QuantCapitalEfficiency.evaluate(
                analysisFromMs, analysisToMs, environment.name(), accountId, observations,
                netIncome, maxGapMs);

        ObjectNode response = baseReport(
                Instant.ofEpochMilli(analysisFromMs), Instant.ofEpochMilli(analysisToMs),
                generatedAt, true, accountId);
        response.put("requestedTo", requestedTo.toString());
        if (requestedFrom != null) response.put("requestedFrom", requestedFrom.toString());
        else response.putNull("requestedFrom");
        response.put("windowSeconds", seconds(BigDecimal.valueOf(analysisToMs - analysisFromMs)));
        response.put("bucketSeconds", snapshotProperties.getBucketSeconds())
                .put("maxGapSeconds", properties.getMaxGapSeconds());
        response.put("coverageComplete", result.coverageComplete())
                .put("scopeAligned", result.scopeAligned())
                .put("complete", result.complete())
                .put("efficiencyAvailable", result.efficiencyAvailable())
                .put("zeroDenominator", result.zeroDenominator())
                .put("zeroMarginCovered", result.zeroMarginCovered());

        ObjectNode coverage = response.putObject("coverage");
        coverage.put("complete", result.coverageComplete())
                .put("coverageMilliseconds", result.coverageMilliseconds())
                .put("coverageSeconds", result.coverageSeconds())
                .put("coverageRatio", result.coverageRatio())
                .put("expiredMilliseconds", result.expiredMilliseconds())
                .put("gapCount", result.gaps().size());
        ArrayNode coveredSegments = coverage.putArray("coveredSegments");
        for (QuantCapitalEfficiency.Segment segment : result.coveredSegments()) {
            coveredSegments.addObject()
                    .put("from", Instant.ofEpochMilli(segment.fromMs()).toString())
                    .put("to", Instant.ofEpochMilli(segment.toMs()).toString())
                    .put("durationMilliseconds", segment.toMs() - segment.fromMs());
        }
        ArrayNode expiredSegments = coverage.putArray("expiredSegments");
        for (QuantCapitalEfficiency.Gap gap : result.gaps()) {
            expiredSegments.addObject()
                    .put("from", Instant.ofEpochMilli(gap.fromMs()).toString())
                    .put("to", Instant.ofEpochMilli(gap.toMs()).toString())
                    .put("durationMilliseconds", gap.toMs() - gap.fromMs())
                    .put("reason", gap.reason());
        }
        ArrayNode gaps = coverage.putArray("gaps");
        for (QuantCapitalEfficiency.Gap gap : result.gaps()) {
            gaps.addObject().put("from", Instant.ofEpochMilli(gap.fromMs()).toString())
                    .put("to", Instant.ofEpochMilli(gap.toMs()).toString())
                    .put("durationMilliseconds", gap.toMs() - gap.fromMs())
                    .put("reason", gap.reason());
        }

        ObjectNode sampleNode = response.putObject("samples");
        sampleNode.put("inputCount", result.inputSnapshotCount())
                .put("uniqueCount", result.uniqueSnapshotCount())
                .put("validMarginCount", result.validMarginSnapshotCount())
                .put("duplicateIgnoredCount", result.duplicateIgnoredCount())
                .put("conflictingDuplicateCount", result.conflictingDuplicateCount())
                .put("validIntervalCount", result.validIntervalCount())
                .put("zeroMarginIntervalCount", result.zeroMarginIntervalCount())
                .put("outsideAnchorUsed", result.outsideAnchorUsed());

        ObjectNode denominator = response.putObject("denominator");
        denominator.put("available", result.averageOccupiedUsdt() != null);
        nullable(denominator, "capitalTimeUsdtSeconds", result.capitalTimeUsdtSeconds());
        nullable(denominator, "capitalTimeUsdtHours", result.capitalTimeUsdtHours());
        nullable(denominator, "averageOccupiedUsdt", result.averageOccupiedUsdt());
        denominator.put("zeroMarginCovered", result.zeroMarginCovered());

        ObjectNode numerator = response.putObject("numerator");
        numerator.put("from", Instant.ofEpochMilli(netIncome.fromMs()).toString())
                .put("to", Instant.ofEpochMilli(netIncome.toMs()).toString())
                .put("environment", netIncome.environment())
                .put("accountId", netIncome.accountId())
                .put("currency", netIncome.currency())
                .put("complete", netIncome.complete())
                .put("billCount", netIncome.billCount())
                .put("tradeBillCount", netIncome.tradeBillCount())
                .put("fundingBillCount", netIncome.fundingBillCount())
                .put("transferBillCount", netIncome.transferBillCount())
                .put("unclassifiedBillCount", netIncome.unclassifiedBillCount());
        nullable(numerator, "reasonCode", netIncome.reasonCode());
        nullable(numerator, "netRealizedPnl", netIncome.netRealizedPnl());
        nullable(numerator, "grossRealizedPnl", netIncome.grossRealizedPnl());
        nullable(numerator, "tradingFees", netIncome.tradingFees());
        nullable(numerator, "fundingPnl", netIncome.fundingPnl());
        nullable(numerator, "transferIn", netIncome.transferIn());
        nullable(numerator, "transferOut", netIncome.transferOut());
        nullable(numerator, "netExternalFlow", netIncome.netExternalFlow());
        nullable(numerator, "billSetDigest", netIncome.billSetDigest());
        writeWatermark(numerator, netIncome.watermark());

        ObjectNode efficiency = response.putObject("efficiency");
        efficiency.put("available", result.efficiencyAvailable())
                .put("zeroDenominator", result.zeroDenominator())
                .put("annualization", "NONE");
        nullable(efficiency, "ratio", result.efficiencyRatio());
        nullable(efficiency, "percent", result.efficiencyPercent());
        ArrayNode reasonCodes = response.putArray("reasonCodes");
        result.reasonCodes().forEach(reasonCodes::add);
        response.put("message", message(result, netIncome));
        return response;
    }

    private ObjectNode emptyReport(Instant requestedFrom, Instant requestedTo, Instant generatedAt,
                                   boolean enabled, String accountId, String message, String reason) {
        Instant to = requestedTo;
        Instant from = requestedFrom != null ? requestedFrom : to.minusMillis(DEFAULT_WINDOW_MILLIS);
        ObjectNode response = baseReport(from, to, generatedAt, enabled, accountId);
        response.put("requestedTo", requestedTo.toString());
        if (requestedFrom == null) response.putNull("requestedFrom");
        else response.put("requestedFrom", requestedFrom.toString());
        response.put("windowSeconds", seconds(BigDecimal.valueOf(Math.max(0, to.toEpochMilli() - from.toEpochMilli()))))
                .put("bucketSeconds", snapshotProperties.getBucketSeconds())
                .put("maxGapSeconds", properties.getMaxGapSeconds())
                .put("coverageComplete", false).put("scopeAligned", false).put("complete", false)
                .put("efficiencyAvailable", false).put("zeroDenominator", false)
                .put("zeroMarginCovered", false);
        ObjectNode coverage = response.putObject("coverage");
        coverage.put("complete", false).put("coverageMilliseconds", 0).put("coverageSeconds", 0)
                .put("coverageRatio", BigDecimal.ZERO).put("expiredMilliseconds", 0).put("gapCount", 0);
        coverage.putArray("coveredSegments");
        coverage.putArray("expiredSegments");
        coverage.putArray("gaps");
        response.putObject("samples").put("inputCount", 0).put("uniqueCount", 0)
                .put("validMarginCount", 0).put("duplicateIgnoredCount", 0)
                .put("conflictingDuplicateCount", 0).put("validIntervalCount", 0)
                .put("zeroMarginIntervalCount", 0).put("outsideAnchorUsed", false);
        response.putObject("denominator").put("available", false)
                .putNull("capitalTimeUsdtSeconds").putNull("capitalTimeUsdtHours")
                .putNull("averageOccupiedUsdt").put("zeroMarginCovered", false);
        QuantCapitalEfficiency.NetIncome unavailable = QuantCapitalEfficiency.NetIncome.unavailable(
                from.toEpochMilli(), to.toEpochMilli(), environment.name(), accountId,
                QuantCapitalEfficiency.CURRENCY, reason);
        ObjectNode numerator = response.putObject("numerator");
        numerator.put("from", from.toString()).put("to", to.toString())
                .put("environment", environment.name());
        nullable(numerator, "accountId", accountId);
        numerator.put("currency", "USDT").put("complete", false).put("billCount", 0)
                .put("tradeBillCount", 0).put("fundingBillCount", 0)
                .put("transferBillCount", 0).put("unclassifiedBillCount", 0)
                .put("reasonCode", reason).putNull("netRealizedPnl").putNull("grossRealizedPnl")
                .putNull("tradingFees").putNull("fundingPnl").putNull("transferIn")
                .putNull("transferOut").putNull("netExternalFlow").putNull("billSetDigest");
        writeWatermark(numerator, unavailable.watermark());
        response.putObject("efficiency").put("available", false).put("zeroDenominator", false)
                .put("annualization", "NONE").putNull("ratio").putNull("percent");
        response.putArray("reasonCodes").add(reason);
        response.put("message", message);
        return response;
    }

    private ObjectNode baseReport(Instant from, Instant to, Instant generatedAt, boolean enabled,
                                  String accountId) {
        ObjectNode response = mapper.createObjectNode()
                .put("enabled", enabled)
                .put("scope", QuantCapitalEfficiency.SCOPE)
                .put("environment", environment.name())
                .put("currency", QuantCapitalEfficiency.CURRENCY)
                .put("from", from.toString())
                .put("to", to.toString())
                .put("generatedAt", generatedAt.toString())
                .put("definition", QuantCapitalEfficiency.DEFINITION)
                .put("intervalRule", QuantCapitalEfficiency.INTERVAL_RULE)
                .put("formula", QuantCapitalEfficiency.FORMULA)
                .put("efficiencyFormula", QuantCapitalEfficiency.EFFICIENCY_FORMULA);
        if (accountId == null) response.putNull("accountId");
        else response.put("accountId", accountId);
        return response;
    }

    private static String message(QuantCapitalEfficiency.Result result,
                                  QuantCapitalEfficiency.NetIncome income) {
        if (result.efficiencyAvailable()) {
            String watermark = income.watermark() != null && income.watermark().reused()
                    ? "本次沿用最近一次已提交的账单覆盖水位，未把进行中的新同步窗口当作已覆盖。"
                    : "";
            return "已在同一时间窗、同一环境与账户下，用已核对净收益除以时间加权平均占用保证金；"
                    + "结果为区间效率，未做年化。" + watermark;
        }
        if (!result.coverageComplete()) {
            return "保证金快照存在缺口或有效覆盖不足，平均占用仅按有效区间展示，区间效率不计算。";
        }
        if (result.zeroDenominator()) {
            return "有效覆盖区间内平均占用保证金为零，区间效率不可计算，不按无穷大或零替代。";
        }
        if (!income.complete() || income.netRealizedPnl() == null) {
            return "同期净收益流水未完整覆盖该时间窗或范围不一致，区间效率不计算。";
        }
        return "当前口径不一致，区间效率不计算。";
    }

    private boolean identityMatches(String accountId, long credentialVersion) {
        return credentialVersion == source.credentialVersion()
                && environment == source.environment()
                && accountId.equals(validAccountId(source.accountId()));
    }

    private static void writeWatermark(ObjectNode numerator,
                                       QuantCapitalEfficiency.IncomeWatermark watermark) {
        ObjectNode node = numerator.putObject("watermark");
        node.put("syncStatus", watermark.syncStatus());
        nullable(node, "syncPhase", watermark.syncPhase());
        node.put("committed", watermark.committed())
                .put("reused", watermark.reused())
                .put("queryCovered", watermark.queryCovered());
        nullableInstant(node, "windowFrom", watermark.windowFromMs());
        nullableInstant(node, "windowTo", watermark.windowToMs());
        nullableInstant(node, "coveredFrom", watermark.coveredFromMs());
        nullableInstant(node, "coveredTo", watermark.coveredToMs());
        nullable(node, "runId", watermark.runId());
        nullable(node, "reasonCode", watermark.reasonCode());
    }

    private static void nullableInstant(ObjectNode node, String field, Long epochMillis) {
        if (epochMillis == null) node.putNull(field);
        else node.put(field, Instant.ofEpochMilli(epochMillis).toString());
    }

    private static Instant parseInstant(String value, Instant now, String field) {
        if (value == null || value.isBlank()) return now;
        try {
            return Instant.parse(value);
        } catch (RuntimeException ignored) {
            try {
                return OffsetDateTime.parse(value).toInstant();
            } catch (RuntimeException exception) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "资本使用效率 " + field + " 时间格式无效。");
            }
        }
    }

    private static String validAccountId(String value) {
        return value != null && value.matches("[A-Za-z0-9_-]{1,128}") ? value : null;
    }

    private static long bucketFloor(long value, long bucketMs) {
        return Math.floorDiv(value, bucketMs) * bucketMs;
    }

    private static BigDecimal seconds(BigDecimal milliseconds) {
        return milliseconds.divide(new BigDecimal("1000"), 18, java.math.RoundingMode.HALF_UP);
    }

    private static void nullable(ObjectNode node, String field, Object value) {
        if (value == null) node.putNull(field);
        else if (value instanceof BigDecimal decimal) node.put(field, decimal);
        else if (value instanceof String text) node.put(field, text);
        else node.putPOJO(field, value);
    }
}
