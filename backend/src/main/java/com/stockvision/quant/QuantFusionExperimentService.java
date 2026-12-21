package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.auth.AuthPrincipal;
import com.stockvision.crypto.Candle;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Synchronous, read-only fusion orchestration over the 20C persistent research-job registry. */
@Service
public class QuantFusionExperimentService {
    static final String EXPERIMENT_TYPE = "MULTI_FACTOR_FUSION_V1";
    static final String ALGORITHM_VERSION = QuantFusionExperimentRepository.ALGORITHM_VERSION;
    private static final Set<String> FIELDS = Set.of("instIds", "bar", "bars", "horizon", "idempotencyKey");
    private static final int MAX_ERROR = 1800;

    private final QuantTradingService history;
    private final QuantServiceClient quant;
    private final QuantFusionExperimentRepository repository;
    private final QuantFusionExperimentProperties properties;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final Semaphore computeSlots = new Semaphore(1);

    @Autowired
    public QuantFusionExperimentService(QuantTradingService history, QuantServiceClient quant,
                                        QuantFusionExperimentRepository repository,
                                        QuantFusionExperimentProperties properties, ObjectMapper mapper) {
        this(history, quant, repository, properties, mapper, Clock.systemUTC());
    }

    QuantFusionExperimentService(QuantTradingService history, QuantServiceClient quant,
                                 QuantFusionExperimentRepository repository,
                                 QuantFusionExperimentProperties properties, ObjectMapper mapper, Clock clock) {
        this.history = history;
        this.quant = quant;
        this.repository = repository;
        this.properties = properties;
        this.mapper = mapper;
        this.clock = clock;
    }

    public JsonNode create(AuthPrincipal principal, String headerIdempotencyKey, JsonNode body) {
        ObjectNode request = normalizeRequest(body);
        String idempotencyKey = validateIdempotencyKey(headerIdempotencyKey,
                body == null ? null : body.path("idempotencyKey").asText(null));
        String requestDigest = digest(request);
        var existing = repository.findIdempotent(principal.accountId(), idempotencyKey).orElse(null);
        if (existing != null) {
            if (!requestDigest.equals(existing.requestDigest())) {
                throw conflict("同一幂等键已用于不同的融合请求。");
            }
            return view(existing, true);
        }
        if (!effectiveEnabled()) throw conflict("多因子融合已停用，可在设置中恢复后重新运行。");
        if (!computeSlots.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                "已有融合实验正在计算，请稍后重试；原幂等键可继续查询。");
        try {
            long now = clock.millis();
            String id = UUID.randomUUID().toString();
            QuantResearchJobRepository.JobRow task;
            try {
                task = repository.insert(id, principal.username(), principal.accountId(), idempotencyKey,
                        requestDigest, request.toString(), now);
            } catch (DuplicateKeyException raced) {
                QuantResearchJobRepository.JobRow found = repository
                        .findIdempotent(principal.accountId(), idempotencyKey).orElseThrow(() -> raced);
                if (!requestDigest.equals(found.requestDigest())) throw conflict("同一幂等键已用于不同的融合请求。");
                return view(found, true);
            }
            return run(task, request, now);
        } finally {
            computeSlots.release();
        }
    }

    public JsonNode list(AuthPrincipal principal, int requestedLimit) {
        long now = clock.millis();
        repository.recoverExpired(now);
        int limit = Math.max(1, Math.min(100, requestedLimit <= 0 ? properties.getMaxRecords() : requestedLimit));
        ObjectNode response = mapper.createObjectNode();
        ArrayNode tasks = response.putArray("tasks");
        for (var task : repository.list(principal.accountId(), limit)) tasks.add(view(task, false));
        response.set("settings", settings());
        return response;
    }

    public JsonNode detail(AuthPrincipal principal, String id) {
        repository.recoverExpired(clock.millis());
        var task = repository.findOwned(id, principal.accountId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "融合实验任务不存在。"));
        return view(task, true);
    }

    public JsonNode setEnabled(AuthPrincipal principal, JsonNode body) {
        if (body == null || !body.isObject() || body.size() != 1 || !body.path("enabled").isBoolean()) {
            throw invalid("设置请求必须仅包含布尔字段 enabled。");
        }
        repository.saveSetting(body.path("enabled").booleanValue(), principal.username(), clock.millis());
        return settings();
    }

    public JsonNode settings() {
        var stored = repository.setting();
        boolean operatorEnabled = stored == null || stored.enabled();
        ObjectNode result = mapper.createObjectNode();
        result.put("configuredEnabled", properties.isEnabled());
        result.put("operatorEnabled", operatorEnabled);
        result.put("enabled", properties.isEnabled() && operatorEnabled);
        result.putNull("updatedBy");
        result.putNull("updatedAt");
        if (stored != null) {
            result.put("updatedBy", stored.updatedBy());
            result.put("updatedAt", Instant.ofEpochMilli(stored.updatedAtMs()).toString());
        }
        return result;
    }

    JsonNode view(QuantResearchJobRepository.JobRow task, boolean detail) {
        ObjectNode node = mapper.createObjectNode();
        node.put("taskId", task.id());
        node.put("taskType", task.taskType());
        node.put("status", task.status());
        node.put("progress", task.progress());
        node.put("message", task.message());
        node.put("requestDigest", task.requestDigest());
        node.put("inputDigest", task.inputDigest());
        node.put("strategyVersion", task.strategyVersion());
        node.put("algorithmVersion", task.algorithmVersion());
        putInstant(node, "createdAt", task.createdAtMs());
        putInstant(node, "startedAt", task.startedAtMs());
        putInstant(node, "finishedAt", task.finishedAtMs());
        putInstant(node, "updatedAt", task.updatedAtMs());
        node.put("failureCode", failureCode(task));
        node.put("failureReason", failureReason(task));
        node.set("request", parseOrNull(task.inputJson()));
        if (detail) {
            node.set("result", parseOrNull(task.resultJson()));
            ArrayNode events = node.putArray("events");
            for (var event : repository.events(task.id(), 0)) {
                events.addObject().put("sequence", event.sequence()).put("kind", event.type())
                        .put("at", Instant.ofEpochMilli(event.createdAtMs()).toString())
                        .set("payload", parseOrNull(event.payloadJson()));
            }
        }
        return node;
    }

    private JsonNode run(QuantResearchJobRepository.JobRow task, ObjectNode request, long createdAt) {
        String snapshotDigest = null;
        try {
            ObjectNode snapshot = prepareSnapshot(request);
            snapshotDigest = digest(snapshot);
            snapshot.put("sourceDigest", snapshotDigest);
            long now = clock.millis();
            repository.markRunning(task.id(), "fusion-request-" + UUID.randomUUID(), snapshotDigest,
                    now, now + properties.getLeaseMs());
            JsonNode report = quant.fusionExperiment(snapshot);
            validateReport(report, snapshotDigest);
            repository.complete(task.id(), snapshotDigest, report.path("registryDigest").asText(),
                    report.path("algorithmVersion").asText(), report.toString(), clock.millis());
            return view(requireTask(task.ownerAccountId(), task.id()), true);
        } catch (Exception failure) {
            String code = failureCode(failure);
            String reason = safeReason(failure);
            repository.fail(task.id(), snapshotDigest, code, reason, clock.millis());
            return view(requireTask(task.ownerAccountId(), task.id()), true);
        }
    }

    private ObjectNode prepareSnapshot(ObjectNode request) {
        String bar = request.path("bar").asText();
        long interval = QuantBacktestRequest.intervalMillis(bar);
        int bars = request.path("bars").asInt();
        int horizon = request.path("horizon").asInt();
        long end = Math.floorDiv(clock.millis() - 15_000, interval) * interval;
        ObjectNode snapshot = mapper.createObjectNode().put("experimentType", EXPERIMENT_TYPE)
                .put("bar", bar).put("bars", bars).put("horizon", horizon).put("closedThrough", end);
        ArrayNode series = snapshot.putArray("series");
        for (JsonNode instrument : request.path("instIds")) {
            String instId = instrument.asText();
            List<Candle> candles = history.confirmedWindow(instId, bar, end - bars * interval, end);
            if (candles.size() != bars) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                        instId + " 的连续已收盘 K 线不足。");
            }
            ArrayNode rows = mapper.createArrayNode();
            for (int index = 0; index < candles.size(); index++) {
                Candle candle = candles.get(index);
                long openTime = timestamp(candle.datetime());
                if (openTime != end - (bars - index) * interval) {
                    throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                            instId + " 的 K 线时间未对齐。");
                }
                if (!Boolean.TRUE.equals(candle.confirmed())) {
                    throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                            instId + " 包含未确认 K 线。");
                }
                ArrayNode row = rows.addArray();
                row.add(openTime).add(positive(candle.open(), "开盘价")).add(positive(candle.high(), "最高价"))
                        .add(positive(candle.low(), "最低价")).add(positive(candle.close(), "收盘价"));
            }
            series.addObject().put("instId", instId).set("rows", rows);
        }
        return snapshot;
    }

    private void validateReport(JsonNode report, String expectedDigest) {
        if (report == null || !report.isObject()
                || !EXPERIMENT_TYPE.equals(report.path("experimentType").asText())
                || !ALGORITHM_VERSION.equals(report.path("algorithmVersion").asText())
                || !expectedDigest.equals(report.path("inputSha256").asText())
                || !sha256(report.path("registryDigest").asText())
                || !report.path("groups").isArray() || report.path("groups").isEmpty()
                || !report.path("factors").isArray() || report.path("factors").isEmpty()
                 || !report.path("conditions").isObject()
                 || !report.path("conditions").path("costBasis").asText("").equals("OPEN_AND_CLOSE_NOTIONAL")
                 || !report.path("conditions").path("costSource").asText("").equals("FIXED_RESEARCH_ASSUMPTION")
                 || !report.path("conditions").path("costScope").asText("").equals(
                         "ALL_STRATEGY_BENCHMARK_SINGLE_FACTOR_AND_LEAVE_ONE_OUT_GROUPS")
                 || !report.path("conditions").path("fundingIncluded").isBoolean()
                 || !report.path("conditions").path("costBpsPerSide").isIntegralNumber()
                 || report.path("conditions").path("costBpsPerSide").asInt() != 10
                 || !report.path("conditions").path("openCostBps").isIntegralNumber()
                 || report.path("conditions").path("openCostBps").asInt() != 10
                 || !report.path("conditions").path("closeCostBps").isIntegralNumber()
                 || report.path("conditions").path("closeCostBps").asInt() != 10
                 || !report.path("costModel").isObject()
                 || !ALGORITHM_VERSION.equals(report.path("costModel").path("version").asText())
                 || !report.path("costModel").path("source").asText("").equals("FIXED_RESEARCH_ASSUMPTION")
                 || !report.path("costModel").path("basis").asText("").equals("OPEN_AND_CLOSE_NOTIONAL")
                 || !report.path("costModel").path("openBps").isIntegralNumber()
                 || report.path("costModel").path("openBps").asInt() != 10
                 || !report.path("costModel").path("closeBps").isIntegralNumber()
                 || report.path("costModel").path("closeBps").asInt() != 10
                 || !report.path("costModel").path("fundingIncluded").isBoolean()
                 || report.path("conditions").path("fundingIncluded").asBoolean()
                         != report.path("costModel").path("fundingIncluded").asBoolean()
                 || !report.path("costModel").path("scope").asText("").equals(
                         "ALL_STRATEGY_BENCHMARK_SINGLE_FACTOR_AND_LEAVE_ONE_OUT_GROUPS")
                || !report.path("training").isObject() || !report.path("evaluation").isObject()
                || !report.path("factorScan").isObject()
                || !report.path("factorScan").path("methodVersion").isIntegralNumber()
                || !report.path("factorScan").path("inputSha256").isTextual()
                || !report.path("registry").path("factors").isArray()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "融合研究服务返回了不完整的锁定结果。");
        }
        for (JsonNode group : report.path("groups")) {
            if (!group.path("summary").path("net").isNumber()
                    || !group.path("summary").path("benchmarkNet").isNumber()
                    || !group.path("comparability").isObject()
                    || !group.path("summary").path("periods").isIntegralNumber()
                    || !group.path("summary").path("skippedPeriods").isIntegralNumber()
                    || !group.path("benchmarkMethod").asText("").contains("V2_SIDE_COST")) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "融合研究服务返回的分组结果不完整。");
            }
        }
        for (JsonNode factor : report.path("factors")) {
            if (!factor.path("groupStrategyDelta").isNumber()
                    || !factor.path("coverageAndSkipDelta").isNumber()
                    || !factor.path("matchedSamples").isIntegralNumber()
                    || !factor.path("recomputedSamples").isIntegralNumber()
                    || !factor.path("comparable").isBoolean()
                    || !factor.path("negativeIncrement").isBoolean()
                    || !factor.path("noIncrement").isBoolean()) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "融合研究服务返回的逐一移除归因不完整。");
            }
        }
        JsonNode contribution = report.path("contribution");
        if (!contribution.isObject() || contribution.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "融合研究服务返回的逐一移除归因不完整。");
        }
        contribution.fields().forEachRemaining(entry -> {
            JsonNode delta = entry.getValue();
            if (!delta.path("delta").isNumber() || !delta.path("subsetContribution").isNumber()
                    || !delta.path("coverageAndSkipDelta").isNumber()
                    || !delta.path("matchedSamples").isIntegralNumber()
                    || !delta.path("recomputedSamples").isIntegralNumber()
                    || !delta.path("comparable").isBoolean()
                    || !delta.path("negativeIncrement").isBoolean()
                    || !delta.path("noIncrement").isBoolean()) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "融合研究服务返回的逐一移除归因不完整。");
            }
        });
    }

    private ObjectNode normalizeRequest(JsonNode input) {
        if (input == null || !input.isObject()) throw invalid("融合实验请求必须是 JSON 对象。");
        input.fieldNames().forEachRemaining(name -> {
            if (!FIELDS.contains(name)) throw invalid("融合实验请求包含未允许的字段：" + name);
        });
        JsonNode ids = input.path("instIds");
        if (!ids.isArray() || ids.size() < 2 || ids.size() > 4) throw invalid("请选择 2 至 4 个永续合约。");
        var instruments = new LinkedHashSet<String>();
        for (JsonNode id : ids) {
            if (!id.isTextual() || !QuantInstruments.swap(id.textValue()) || !instruments.add(id.textValue())) {
                throw invalid("请选择不同的有效 OKX USDT 永续合约。");
            }
        }
        String bar = input.path("bar").asText("");
        if (QuantBacktestRequest.intervalMillis(bar) == null) throw invalid("融合周期仅支持 15m、1H、4H。");
        int bars = integer(input.path("bars"));
        int horizon = integer(input.path("horizon"));
        if (bars < 300 || bars > 600) throw invalid("K 线根数应为 300 至 600。");
        if (!Set.of(1, 3, 6).contains(horizon)) throw invalid("观察期应为 1、3 或 6 根 K 线。");
        ObjectNode normalized = mapper.createObjectNode();
        ArrayNode array = normalized.putArray("instIds");
        for (String instrument : instruments) array.add(instrument);
        normalized.put("bar", bar).put("bars", bars).put("horizon", horizon);
        return normalized;
    }

    private QuantResearchJobRepository.JobRow requireTask(String ownerAccountId, String id) {
        return repository.findOwned(id, ownerAccountId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "融合实验任务不存在。"));
    }

    private String validateIdempotencyKey(String header, String body) {
        String value = header != null && !header.isBlank() ? header : body;
        if (value == null || value.length() < 8 || value.length() > 128
                || value.chars().anyMatch(character -> character < 0x20 || character == 0x7f)) {
            throw invalid("Idempotency-Key 应为 8 至 128 个可打印字符。");
        }
        return value;
    }

    private boolean effectiveEnabled() {
        var stored = repository.setting();
        return properties.isEnabled() && (stored == null || stored.enabled());
    }

    private String digest(JsonNode value) {
        return QuantResearchDigest.sha256(QuantResearchDigest.canonical(value));
    }

    private static double positive(BigDecimal value, String label) {
        if (value == null || value.signum() <= 0 || !Double.isFinite(value.doubleValue())) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, label + "无效。");
        }
        return value.doubleValue();
    }

    private static long timestamp(String value) {
        try {
            return Instant.parse(value).toEpochMilli();
        } catch (DateTimeParseException ignored) {
            try {
                return OffsetDateTime.parse(value).toInstant().toEpochMilli();
            } catch (DateTimeParseException invalid) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "K 线时间格式无效。");
            }
        }
    }

    private static boolean sha256(String value) {
        if (value == null || value.length() != 64) return false;
        try {
            HexFormat.of().parseHex(value);
            return value.equals(value.toLowerCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static int integer(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() ? value.intValue() : -1;
    }

    private JsonNode parseOrNull(String json) {
        if (json == null || json.isBlank()) return mapper.nullNode();
        try {
            return mapper.readTree(json);
        } catch (Exception invalid) {
            return mapper.nullNode();
        }
    }

    private static void putInstant(ObjectNode node, String field, Long value) {
        if (value == null) node.putNull(field);
        else node.put(field, Instant.ofEpochMilli(value).toString());
    }

    private String failureCode(QuantResearchJobRepository.JobRow task) {
        if (!QuantResearchJobRepository.FAILED.equals(task.status())) return null;
        String error = task.error();
        if (error == null || error.isBlank()) return "FUSION_FAILED";
        int separator = error.indexOf(':');
        return separator > 0 ? error.substring(0, separator) : "FUSION_FAILED";
    }

    private String failureReason(QuantResearchJobRepository.JobRow task) {
        String error = task.error();
        if (error == null || error.isBlank()) return null;
        int separator = error.indexOf(':');
        return separator > 0 && error.substring(0, separator).matches("[A-Z0-9_]+")
                ? error.substring(separator + 1).trim() : error;
    }

    private static String failureCode(Exception failure) {
        if (failure instanceof ResponseStatusException status) {
            return "HTTP_" + status.getStatusCode().value();
        }
        return failure.getClass().getSimpleName().toUpperCase(java.util.Locale.ROOT);
    }

    private static String safeReason(Exception failure) {
        String reason = failure instanceof ResponseStatusException status && status.getReason() != null
                ? status.getReason() : "融合研究服务暂不可用，请稍后重试。";
        return reason.length() <= MAX_ERROR ? reason : reason.substring(0, MAX_ERROR);
    }

    private static ResponseStatusException invalid(String detail) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail);
    }

    private static ResponseStatusException conflict(String detail) {
        return new ResponseStatusException(HttpStatus.CONFLICT, detail);
    }
}
