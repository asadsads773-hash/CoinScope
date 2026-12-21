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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class QuantEquitySnapshotService {
    static final String SCOPE = "ACCOUNT_EQUITY_HISTORY";
    static final String TIME_SEMANTICS = "range=[from,to] inclusive by actual sampledAt; "
            + "bucketStart/bucketEnd are storage/query alignment; an outside-window comparisonAnchor "
            + "is marked separately and is never counted as an in-window sample";

    record SampleOutcome(String status, Long bucketStartMs, QuantEquitySnapshotRepository.Row row) { }

    private record Range(Instant from, Instant to) { }

    private final QuantEquitySnapshotSource source;
    private final QuantEquitySnapshotRepository repository;
    private final QuantEquitySnapshotProperties properties;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final OkxTradingEnvironment environment;

    QuantEquitySnapshotService(QuantEquitySnapshotSource source, QuantEquitySnapshotRepository repository,
                               QuantEquitySnapshotProperties properties, ObjectMapper mapper, Clock clock) {
        this.source = source;
        this.repository = repository;
        this.properties = properties;
        this.mapper = mapper;
        this.clock = clock;
        this.environment = source.environment();
    }

    public synchronized SampleOutcome sample() {
        long now = clock.millis();
        long bucketMs = properties.getBucketSeconds() * 1_000L;
        long bucketStartMs = Math.floorDiv(now, bucketMs) * bucketMs;
        long credentialVersion = source.credentialVersion();
        String knownAccountId = validAccountId(source.accountId());
        if (knownAccountId != null) {
            Optional<QuantEquitySnapshotRepository.Row> existing =
                    repository.findBucket(environment, knownAccountId, bucketStartMs);
            if (existing.isPresent()) {
                if (!identityMatches(knownAccountId, credentialVersion)) {
                    return new SampleOutcome("IDENTITY_CHANGED", bucketStartMs, null);
                }
                return new SampleOutcome("DUPLICATE", bucketStartMs, existing.get());
            }
        }

        QuantEquitySnapshotSource.Observation observation = source.observe();
        if (source.credentialVersion() != credentialVersion) {
            return new SampleOutcome("CREDENTIAL_CHANGED", bucketStartMs, null);
        }
        String observedAccountId = validAccountId(observation.accountId());
        String currentAccountId = validAccountId(source.accountId());
        if (knownAccountId != null) {
            if (observedAccountId == null) return new SampleOutcome("NO_ACCOUNT_ID", bucketStartMs, null);
            if (!knownAccountId.equals(observedAccountId)) {
                return new SampleOutcome("ACCOUNT_ID_MISMATCH", bucketStartMs, null);
            }
            if (currentAccountId != null && !knownAccountId.equals(currentAccountId)) {
                return new SampleOutcome("ACCOUNT_ID_MISMATCH", bucketStartMs, null);
            }
        } else {
            if (observedAccountId == null) return new SampleOutcome("NO_ACCOUNT_ID", bucketStartMs, null);
            if (currentAccountId != null && !observedAccountId.equals(currentAccountId)) {
                return new SampleOutcome("ACCOUNT_ID_MISMATCH", bucketStartMs, null);
            }
        }
        String accountId = knownAccountId != null ? knownAccountId : observedAccountId;
        if (!identityMatches(accountId, credentialVersion)) {
            return new SampleOutcome("IDENTITY_CHANGED", bucketStartMs, null);
        }

        Optional<QuantEquitySnapshotRepository.Row> existing =
                repository.findBucket(environment, accountId, bucketStartMs);
        if (existing.isPresent()) {
            if (!identityMatches(accountId, credentialVersion)) {
                return new SampleOutcome("IDENTITY_CHANGED", bucketStartMs, null);
            }
            return new SampleOutcome("DUPLICATE", bucketStartMs, existing.get());
        }

        QuantEquitySnapshotRepository.Row previous =
                repository.latestBeforeBucket(environment, accountId, bucketStartMs).orElse(null);
        if (!identityMatches(accountId, credentialVersion)) {
            return new SampleOutcome("IDENTITY_CHANGED", bucketStartMs, null);
        }
        QuantEquitySnapshotSource.TransferFlow flow;
        Long flowFromMs = null;
        Long flowToMs = null;
        boolean flowBaselineAbsent = previous == null;
        if (previous == null) {
            flow = QuantEquitySnapshotSource.TransferFlow.unavailable("NO_PREVIOUS_SAMPLE");
        } else {
            flowFromMs = previous.sampledAtMs();
            flowToMs = now;
            if (!identityMatches(accountId, credentialVersion)) {
                return new SampleOutcome("IDENTITY_CHANGED", bucketStartMs, null);
            }
            flow = source.transferFlow(Instant.ofEpochMilli(flowFromMs), Instant.ofEpochMilli(flowToMs));
            if (!identityMatches(accountId, credentialVersion)) {
                return new SampleOutcome("IDENTITY_CHANGED", bucketStartMs, null);
            }
        }

        boolean valuationComplete = observation.connected()
                && observation.valuationComplete() && observation.equityUsdt() != null;
        boolean marginComplete = observation.connected()
                && observation.marginComplete() && observation.marginUsedUsdt() != null
                && observation.marginUsedUsdt().signum() >= 0;
        boolean flowUsable = flow.complete() || flowBaselineAbsent;
        boolean complete = valuationComplete && marginComplete && flowUsable;
        String reasonCode = firstFailure(observation, valuationComplete, marginComplete, flow, flowBaselineAbsent);
        QuantEquitySnapshotRepository.Row row = new QuantEquitySnapshotRepository.Row(
                environment.name(), accountId, properties.getBucketSeconds(), bucketStartMs, now, "USDT",
                valuationComplete ? observation.equityUsdt() : null,
                marginComplete ? observation.marginUsedUsdt() : null,
                marginComplete ? "OKX_BALANCE_USDT_IMR" : null,
                flowFromMs, flowToMs,
                flow.complete() ? flow.externalFlowInUsdt() : null,
                flow.complete() ? flow.externalFlowOutUsdt() : null,
                flow.complete() ? flow.externalFlowNetUsdt() : null,
                flow.complete() ? flow.billCount() : null,
                flow.complete() ? flow.digest() : null,
                flow.complete(), valuationComplete, marginComplete, complete,
                reasonCode, flow.complete() ? "OK" : flow.reasonCode(), now);
        if (!identityMatches(accountId, credentialVersion)) {
            return new SampleOutcome("IDENTITY_CHANGED", bucketStartMs, null);
        }
        QuantEquitySnapshotRepository.Row stored = repository.insertIfAbsent(row);
        boolean inserted = stored == row;
        return new SampleOutcome(inserted ? "SAMPLED" : "DUPLICATE", bucketStartMs, stored);
    }

    private boolean identityMatches(String accountId, long credentialVersion) {
        if (source.credentialVersion() != credentialVersion) return false;
        String currentAccountId = validAccountId(source.accountId());
        return currentAccountId == null || currentAccountId.equals(accountId);
    }

    public JsonNode history(String fromText, String toText) {
        Instant now = clock.instant();
        Range range = parseRange(fromText, toText, now);
        if (!properties.isReadEnabled()) return disabledResponse(range, now);

        long bucketMs = properties.getBucketSeconds() * 1_000L;
        long fromMs = range.from().toEpochMilli();
        long toMs = range.to().toEpochMilli();
        long fromBucketMs = Math.floorDiv(fromMs, bucketMs) * bucketMs;
        long toBucketMs = Math.floorDiv(toMs, bucketMs) * bucketMs;
        long expectedBuckets = (toBucketMs - fromBucketMs) / bucketMs + 1;
        if (expectedBuckets > 1_000_000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "权益曲线查询时间桶数量过多。");
        }

        String accountId = validAccountId(source.accountId());
        ObjectNode result = envelope(range, now, true);
        result.put("bucketSeconds", properties.getBucketSeconds());
        result.put("timeSemantics", TIME_SEMANTICS);
        result.put("excludedSampleCount", 0);
        result.put("outsideWindowAnchorCount", 0);
        result.putNull("comparisonAnchor");
        if (accountId == null) {
            result.put("identityStatus", "PENDING_VERIFICATION");
            result.putNull("accountId");
            result.put("complete", false).put("coverageComplete", false);
            result.put("pointCount", 0).put("recordedBucketCount", 0)
                    .put("missingBucketCount", expectedBuckets).put("incompleteRecordCount", 0).put("gapCount", 1);
            ArrayNode points = result.putArray("points");
            points.removeAll();
            var gaps = result.putArray("gaps");
            gaps.addObject().put("from", Instant.ofEpochMilli(fromBucketMs).toString())
                    .put("to", Instant.ofEpochMilli(toBucketMs + bucketMs).toString())
                    .put("bucketCount", expectedBuckets).put("reason", "ACCOUNT_ID_UNAVAILABLE");
            result.put("message", "尚未取得可验证的稳定账户标识；不采用历史表推断，权益历史保持为空，身份待核实。");
            return result;
        }

        result.put("identityStatus", "VERIFIED");
        result.put("accountId", accountId);
        List<QuantEquitySnapshotRepository.Row> rows =
                repository.range(environment, accountId, fromBucketMs, toBucketMs);
        Map<Long, QuantEquitySnapshotRepository.Row> byBucket = new HashMap<>();
        long excludedSampleCount = 0;
        for (QuantEquitySnapshotRepository.Row row : rows) {
            byBucket.put(row.bucketStartMs(), row);
            if (row.sampledAtMs() < fromMs || row.sampledAtMs() > toMs) excludedSampleCount++;
        }
        QuantEquitySnapshotRepository.Row outsideAnchor =
                repository.latestSampleBefore(environment, accountId, fromMs).orElse(null);

        ArrayNode points = result.putArray("points");
        ArrayNode gaps = result.putArray("gaps");
        long recordedCount = 0;
        long missingCount = 0;
        long incompleteCount = 0;
        GapBuilder gapBuilder = new GapBuilder(gaps, mapper);
        BigDecimal anchorEquity = null;
        Instant anchorAt = null;
        BigDecimal pendingFlow = BigDecimal.ZERO;
        boolean pendingFlowKnown = true;
        Long lastRecordedSampledAt = null;
        boolean comparisonAnchorUsed = false;
        if (outsideAnchor != null) {
            if (outsideAnchor.valuationComplete() && outsideAnchor.equityUsdt() != null) {
                anchorEquity = outsideAnchor.equityUsdt();
            }
            anchorAt = Instant.ofEpochMilli(outsideAnchor.sampledAtMs());
            lastRecordedSampledAt = outsideAnchor.sampledAtMs();
        }

        for (long bucket = fromBucketMs; bucket <= toBucketMs; bucket += bucketMs) {
            QuantEquitySnapshotRepository.Row row = byBucket.get(bucket);
            ObjectNode point = points.addObject()
                    .put("bucketStart", Instant.ofEpochMilli(bucket).toString())
                    .put("bucketStartMs", bucket)
                    .put("bucketEnd", Instant.ofEpochMilli(bucket + bucketMs).toString())
                    .put("bucketEndMs", bucket + bucketMs);
            boolean inWindow = row != null && row.sampledAtMs() >= fromMs && row.sampledAtMs() <= toMs;
            if (!inWindow) {
                missingCount++;
                String reason = row == null ? "NO_SNAPSHOT" : "NO_IN_WINDOW_SAMPLE";
                gapBuilder.add(bucket, bucketMs, reason);
                writeMissingPoint(point, reason);
                continue;
            }
            recordedCount++;
            if (!row.complete()) {
                incompleteCount++;
                gapBuilder.add(bucket, bucketMs, row.reasonCode());
            } else {
                gapBuilder.close();
            }

            boolean hasEquity = row.valuationComplete() && row.equityUsdt() != null;
            BigDecimal equityChange = null;
            BigDecimal adjustedChange = null;
            Instant comparisonAt = null;
            boolean comparisonAnchorOutsideWindow = false;
            if (lastRecordedSampledAt != null) {
                boolean contiguousFlow = row.flowComplete() && row.externalFlowNetUsdt() != null
                        && row.flowFromMs() != null && row.flowFromMs().equals(lastRecordedSampledAt)
                        && row.flowToMs() != null && row.flowToMs() == row.sampledAtMs();
                if (contiguousFlow) pendingFlow = pendingFlow.add(row.externalFlowNetUsdt());
                else pendingFlowKnown = false;
                if (hasEquity && anchorEquity != null) {
                    comparisonAt = anchorAt;
                    equityChange = row.equityUsdt().subtract(anchorEquity);
                    if (pendingFlowKnown) adjustedChange = equityChange.subtract(pendingFlow);
                }
            }
            if (hasEquity) {
                anchorEquity = row.equityUsdt();
                anchorAt = Instant.ofEpochMilli(row.sampledAtMs());
                pendingFlow = BigDecimal.ZERO;
                pendingFlowKnown = true;
            }
            lastRecordedSampledAt = row.sampledAtMs();
            comparisonAnchorOutsideWindow = comparisonAt != null && comparisonAt.toEpochMilli() < fromMs;
            if (comparisonAnchorOutsideWindow) comparisonAnchorUsed = true;

            point.put("recorded", true)
                    .put("sampledAt", Instant.ofEpochMilli(row.sampledAtMs()).toString())
                    .put("sampledAtMs", row.sampledAtMs());
            writeNullableDecimal(point, "equity", row.valuationComplete() ? row.equityUsdt() : null);
            writeNullableDecimal(point, "marginUsed", row.marginComplete() ? row.marginUsedUsdt() : null);
            writeNullableText(point, "marginSource", row.marginComplete() ? row.marginSource() : null);
            point.put("valuationComplete", row.valuationComplete())
                    .put("marginComplete", row.marginComplete())
                    .put("flowComplete", row.flowComplete());
            writeNullableText(point, "flowFrom",
                    row.flowComplete() && row.flowFromMs() != null
                            ? Instant.ofEpochMilli(row.flowFromMs()).toString() : null);
            writeNullableDecimal(point, "externalFlowIn",
                    row.flowComplete() ? row.externalFlowInUsdt() : null);
            writeNullableDecimal(point, "externalFlowOut",
                    row.flowComplete() ? row.externalFlowOutUsdt() : null);
            writeNullableDecimal(point, "netExternalFlow",
                    row.flowComplete() ? row.externalFlowNetUsdt() : null);
            if (row.flowComplete() && row.flowBillCount() != null) point.put("flowBillCount", row.flowBillCount());
            else point.putNull("flowBillCount");
            writeNullableText(point, "flowDigest", row.flowComplete() ? row.flowDigest() : null);
            writeNullableDecimal(point, "equityChangeSincePrevious", equityChange);
            writeNullableDecimal(point, "transferAdjustedChangeSincePrevious", adjustedChange);
            writeNullableText(point, "comparisonFrom", comparisonAt == null ? null : comparisonAt.toString());
            point.put("comparisonAnchorOutsideWindow", comparisonAnchorOutsideWindow);
            point.put("complete", row.complete());
            writeNullableText(point, "reasonCode", row.complete() ? null : row.reasonCode());
        }
        gapBuilder.close();

        boolean coverageComplete = missingCount == 0 && incompleteCount == 0;
        result.put("complete", coverageComplete).put("coverageComplete", coverageComplete);
        result.put("pointCount", expectedBuckets).put("recordedBucketCount", recordedCount)
                .put("missingBucketCount", missingCount).put("incompleteRecordCount", incompleteCount)
                .put("gapCount", gaps.size()).put("excludedSampleCount", excludedSampleCount)
                .put("outsideWindowAnchorCount", comparisonAnchorUsed ? 1 : 0);
        if (comparisonAnchorUsed && outsideAnchor != null) writeComparisonAnchor(result, outsideAnchor, range);
        result.put("message", coverageComplete
                ? "权益曲线只按实际 sampledAt 落入查询区间的记录计数；时间桶仅用于存储与查询对齐。"
                    + "剔除划转后的变化仍包含未实现浮动盈亏，不等同于近 7 天已实现净收益。"
                : "查询区间内存在没有实际采样的时间桶或未完整记录；缺失处保持 null，不插值。"
                    + "窗外对比锚点会单独标记，不计入已采样桶，也不把划转计作交易盈利。");
        return result;
    }

    private ObjectNode disabledResponse(Range range, Instant now) {
        ObjectNode result = envelope(range, now, false);
        result.put("bucketSeconds", properties.getBucketSeconds());
        result.put("identityStatus", "PENDING_VERIFICATION");
        result.put("timeSemantics", TIME_SEMANTICS);
        result.putNull("accountId");
        result.put("complete", false).put("coverageComplete", false);
        result.put("pointCount", 0).put("recordedBucketCount", 0).put("missingBucketCount", 0)
                .put("incompleteRecordCount", 0).put("gapCount", 0);
        result.put("excludedSampleCount", 0).put("outsideWindowAnchorCount", 0);
        result.putNull("comparisonAnchor");
        result.putArray("points");
        result.putArray("gaps");
        result.put("message", "权益曲线后台采样与历史读取默认关闭，当前仅使用原有近 7 天收益页面。");
        return result;
    }

    private static void writeComparisonAnchor(ObjectNode result, QuantEquitySnapshotRepository.Row anchor, Range range) {
        ObjectNode node = result.putObject("comparisonAnchor");
        node.put("sampledAt", Instant.ofEpochMilli(anchor.sampledAtMs()).toString())
                .put("sampledAtMs", anchor.sampledAtMs())
                .put("bucketStart", Instant.ofEpochMilli(anchor.bucketStartMs()).toString())
                .put("bucketStartMs", anchor.bucketStartMs())
                .put("outsideQueryWindow", anchor.sampledAtMs() < range.from().toEpochMilli())
                .put("complete", anchor.complete());
        writeNullableDecimal(node, "equity", anchor.valuationComplete() ? anchor.equityUsdt() : null);
    }

    private ObjectNode envelope(Range range, Instant now, boolean enabled) {
        return mapper.createObjectNode()
                .put("enabled", enabled)
                .put("environment", environment.name())
                .put("scope", SCOPE)
                .put("currency", "USDT")
                .put("from", range.from().toString())
                .put("to", range.to().toString())
                .put("generatedAt", now.toString());
    }

    private Range parseRange(String fromText, String toText, Instant now) {
        Instant to = toText == null || toText.isBlank() ? now : parseInstant(toText, "to");
        Instant from = fromText == null || fromText.isBlank()
                ? to.minus(Duration.ofDays(7)) : parseInstant(fromText, "from");
        if (!from.isBefore(to)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "权益曲线开始时间必须早于结束时间。");
        }
        if (Duration.between(from, to).compareTo(Duration.ofDays(properties.getMaxQueryDays())) > 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "权益曲线查询范围不能超过 " + properties.getMaxQueryDays() + " 天。");
        }
        return new Range(from, to);
    }

    private static Instant parseInstant(String value, String field) {
        try {
            return Instant.parse(value);
        } catch (RuntimeException ignored) {
            try {
                return OffsetDateTime.parse(value).toInstant();
            } catch (RuntimeException exception) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "权益曲线 " + field + " 时间格式无效。");
            }
        }
    }

    private static String firstFailure(QuantEquitySnapshotSource.Observation observation,
                                       boolean valuationComplete, boolean marginComplete,
                                       QuantEquitySnapshotSource.TransferFlow flow,
                                       boolean flowBaselineAbsent) {
        if (!observation.connected()) {
            return observation.reasonCode() == null ? "ACCOUNT_DISCONNECTED" : observation.reasonCode();
        }
        if (!valuationComplete) return "EQUITY_UNAVAILABLE";
        if (!marginComplete) return "MARGIN_UNAVAILABLE";
        if (!flow.complete() && !flowBaselineAbsent) {
            return flow.reasonCode() == null ? "FLOW_INCOMPLETE" : flow.reasonCode();
        }
        return "OK";
    }

    private static String validAccountId(String value) {
        return value != null && value.matches("[A-Za-z0-9_-]{1,128}") ? value : null;
    }

    private static void writeMissingPoint(ObjectNode point, String reason) {
        point.put("recorded", false).putNull("sampledAt").putNull("sampledAtMs")
                .putNull("equity").putNull("marginUsed").putNull("marginSource")
                .put("valuationComplete", false).put("marginComplete", false).put("flowComplete", false)
                .putNull("flowFrom").putNull("externalFlowIn").putNull("externalFlowOut")
                .putNull("netExternalFlow").putNull("flowBillCount").putNull("flowDigest")
                .putNull("equityChangeSincePrevious").putNull("transferAdjustedChangeSincePrevious")
                .putNull("comparisonFrom").put("comparisonAnchorOutsideWindow", false)
                .put("complete", false).put("reasonCode", reason);
    }

    private static void writeNullableDecimal(ObjectNode point, String field, BigDecimal value) {
        if (value == null) point.putNull(field); else point.put(field, value);
    }

    private static void writeNullableText(ObjectNode point, String field, String value) {
        if (value == null) point.putNull(field); else point.put(field, value);
    }

    private static final class GapBuilder {
        private final ArrayNode gaps;
        private final ObjectMapper mapper;
        private long fromBucketMs = -1;
        private long toBucketMs = -1;
        private long bucketMs = -1;
        private long count;
        private String reason;

        private GapBuilder(ArrayNode gaps, ObjectMapper mapper) {
            this.gaps = gaps;
            this.mapper = mapper;
        }

        private void add(long bucket, long bucketMs, String reason) {
            if (this.reason != null && this.reason.equals(reason) && bucket == toBucketMs + bucketMs) {
                toBucketMs = bucket;
                this.bucketMs = bucketMs;
                count++;
                return;
            }
            close();
            fromBucketMs = bucket;
            toBucketMs = bucket;
            this.bucketMs = bucketMs;
            count = 1;
            this.reason = reason;
        }

        private void close() {
            if (reason == null) return;
            gaps.add(mapper.createObjectNode()
                    .put("from", Instant.ofEpochMilli(fromBucketMs).toString())
                    .put("to", Instant.ofEpochMilli(toBucketMs + bucketMs).toString())
                    .put("bucketCount", count)
                    .put("reason", reason));
            reason = null;
            count = 0;
        }
    }
}
