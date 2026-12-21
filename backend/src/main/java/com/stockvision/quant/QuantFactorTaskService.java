package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class QuantFactorTaskService {
    static final String TYPE_FACTOR_SCAN = "FACTOR_SCAN";
    static final int METHOD_VERSION = 3;
    static final int SEARCH_VERSION = 2;
    static final int DECISION_POLICY_VERSION = 1;
    static final int LOOKBACK_BARS = 20;
    static final int COST_BPS = 8;
    static final double ALPHA = 0.05;
    static final int MIN_SELECTION_SAMPLES = 8;
    static final String BUCKET_RULE = "disjoint_equal_count_tertiles_v1";
    static final List<String> FORMULAS = List.of("momentum", "deviation", "volatility");
    static final java.util.Map<String, String> FORMULAS_V2 = java.util.Map.of(
            "momentum", "ln(close[t]) - ln(close[t-20])",
            "deviation", "(ln(close[t]) - mean(ln(close[t-19..t]))) / pstdev(ln(close[t-19..t]))",
            "volatility", "pstdev(ln(close[k]) - ln(close[k-1]) for k=t-19..t)");
    static final String INVALIDATION = "失效条件：样本少于 8、开发或留出方向与假设相反、"
            + "Bonferroni 校正后 p 值大于 alpha，或成本后贡献不大于 0；"
            + "公式版本、回看期、观察期或成本口径变化须创建新研究版本。";
    private static final Set<String> ALLOWED_FIELDS = Set.of("instIds", "bar", "bars", "horizon");

    record Hypothesis(String formulaId, int formulaVersion, int lookbackBars, int direction, int costBps,
                      String formulaExpression, String instId, String bar, int horizon, String hypothesisKey,
                      String rawMetricsKey, String evaluationKey, String source, String applicableMarket,
                      String predictionTarget,
                      String invalidationCondition) { }

    private final QuantFactorTaskStore store;
    private final QuantFactorTaskProperties properties;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final String codeRevision;

    @Autowired
    public QuantFactorTaskService(QuantFactorTaskStore store, QuantFactorTaskProperties properties,
                                  ObjectMapper mapper, ApplicationBuildInfo build) {
        this(store, properties, mapper, Clock.systemUTC(), build.revision());
    }

    QuantFactorTaskService(QuantFactorTaskStore store, QuantFactorTaskProperties properties, ObjectMapper mapper,
                           Clock clock, String codeRevision) {
        this.store = store;
        this.properties = properties;
        this.mapper = mapper;
        this.clock = clock;
        this.codeRevision = codeRevision == null || codeRevision.isBlank() ? "unknown" : codeRevision;
    }

    public JsonNode submit(String ownerId, String idempotencyKey, JsonNode body) {
        requireEnabled();
        String key = validateIdempotencyKey(idempotencyKey);
        ObjectNode request = normalizeRequest(body);
        String requestSha = requestSha(request);
        QuantFactorTaskStore.TaskRow existing = store.findTaskByIdempotency(ownerId, key).orElse(null);
        if (existing != null) return idempotentExisting(existing, requestSha);
        long now = clock.millis();
        String id = UUID.randomUUID().toString();
        var pending = new QuantFactorTaskStore.NewTask(id, ownerId, "MANUAL", true, null, key, requestSha, null,
                METHOD_VERSION, SEARCH_VERSION, codeRevision, null, "QUEUED", hypothesisCount(request),
                properties.getMaxAttempts(), json(request), now);
        QuantFactorTaskStore.TaskRow task;
        try {
            task = store.insertTask(pending);
        } catch (DuplicateKeyException raced) {
            QuantFactorTaskStore.TaskRow found = store.findTaskByIdempotency(ownerId, key)
                    .orElseThrow(() -> raced);
            return idempotentExisting(found, requestSha);
        }
        store.addEvent(task.id(), "QUEUED", "因子自动挖掘任务已登记。", null, now);
        return summary(task);
    }

    public JsonNode list(String ownerId, String type) {
        String trigger = normalizeType(type);
        ObjectNode response = mapper.createObjectNode();
        ArrayNode tasks = response.putArray("tasks");
        for (var task : store.listTasks(ownerId)) tasks.add(summary(task));
        ObjectNode schedule = response.putObject("schedule");
        boolean operatorEnabled = scheduleEnabled();
        boolean effective = effectiveScheduleEnabled(operatorEnabled);
        schedule.put("enabled", effective);
        schedule.put("operatorEnabled", operatorEnabled);
        schedule.put("configuredEnabled", properties.isScheduleEnabled());
        schedule.put("workerEnabled", properties.isEnabled());
        return response;
    }

    public JsonNode detail(String ownerId, String id) {
        var task = readable(ownerId, id);
        ObjectNode response = summaryObject(task);
        ObjectNode progress = (ObjectNode) response.path("progress");
        progress.put("completed", task.progressCompleted());
        progress.put("total", task.progressTotal());
        ArrayNode trials = response.putArray("trials");
        for (var trial : store.trials(task.id())) trials.add(trialJson(trial));
        ArrayNode events = response.putArray("events");
        for (var event : store.events(task.id())) events.add(eventJson(event));
        response.set("result", parseOrNull(task.resultJson()));
        response.set("leakageCheck", parseOrNull(task.leakageCheckJson()));
        return response;
    }

    public JsonNode cancel(String ownerId, String id) {
        var task = requireTask(id);
        if (!manageable(ownerId, task.ownerId())) throw forbidden("只能取消自己的研究任务。");
        if (!Set.of("QUEUED", "RUNNING", "DISABLED").contains(task.status())) {
            throw conflict("任务已经结束，无需取消。");
        }
        long now = clock.millis();
        if (store.requestCancel(id, task.ownerId(), now) == 0) throw conflict("任务状态已变化，请刷新后重试。");
        store.addEvent(id, "CANCEL_REQUESTED", "已请求取消研究任务。", null, now);
        return summary(requireTask(id));
    }

    public JsonNode disable(String ownerId, String id) {
        var task = requireTask(id);
        if (!manageable(ownerId, task.ownerId())) throw forbidden("只能停用自己的研究任务。");
        if (!"QUEUED".equals(task.status())) throw conflict("只有排队中的任务可以停用，运行中任务请先取消。");
        long now = clock.millis();
        if (store.disableQueued(id, task.ownerId(), now) == 0) throw conflict("任务状态已变化，请刷新后重试。");
        store.addEvent(id, "DISABLED", "任务已单项停用，尚未开始计算。", null, now);
        return summary(requireTask(id));
    }

    public JsonNode enable(String ownerId, String id) {
        var task = requireTask(id);
        if (!manageable(ownerId, task.ownerId())) throw forbidden("只能恢复自己的研究任务。");
        if (!"DISABLED".equals(task.status())) throw conflict("只有已停用的排队任务可以恢复。");
        long now = clock.millis();
        if (store.enableDisabled(id, task.ownerId(), now) == 0) throw conflict("任务状态已变化，请刷新后重试。");
        store.addEvent(id, "REENABLED", "任务已恢复排队。", null, now);
        return summary(requireTask(id));
    }

    public JsonNode setSchedule(boolean enabled, String updatedBy) {
        if (enabled && (!properties.isEnabled() || !properties.isScheduleEnabled())) {
            throw conflict("部署配置未开启定时调度或研究 Worker，拒绝登记为已启用。");
        }
        long now = clock.millis();
        var row = store.setSetting(QuantFactorTaskStore.SETTING_SCHEDULE, enabled, updatedBy, now);
        ObjectNode response = mapper.createObjectNode();
        response.put("enabled", effectiveScheduleEnabled(row.enabled()));
        response.put("operatorEnabled", row.enabled());
        response.put("configuredEnabled", properties.isScheduleEnabled());
        response.put("workerEnabled", properties.isEnabled());
        response.put("updatedBy", row.updatedBy());
        response.put("updatedAt", Instant.ofEpochMilli(row.updatedAtMs()).toString());
        return response;
    }

    boolean scheduleEnabled() {
        var row = store.setting(QuantFactorTaskStore.SETTING_SCHEDULE);
        return row != null && row.enabled();
    }

    private boolean effectiveScheduleEnabled(boolean operatorEnabled) {
        return properties.isEnabled() && properties.isScheduleEnabled() && operatorEnabled;
    }

    QuantFactorTaskStore.TaskRow ensureScheduledTask(long now) {
        if (!properties.isEnabled() || !properties.isScheduleEnabled() || !scheduleEnabled()) return null;
        ObjectNode request = normalizeRequest(mapper.createObjectNode());
        long interval = QuantBacktestRequest.intervalMillis(request.path("bar").asText());
        long closedThrough = Math.floorDiv(now - 15_000, interval) * interval;
        String requestSha = requestSha(request);
        String scheduleKey = "FACTOR_SCAN:" + sha256(requestSha + "|" + closedThrough + "|" + METHOD_VERSION
                + "|" + SEARCH_VERSION + "|" + codeRevision);
        var existing = store.findTaskByScheduleKey(scheduleKey);
        if (existing.isPresent()) return null;
        String id = UUID.randomUUID().toString();
        var pending = new QuantFactorTaskStore.NewTask(id, QuantFactorTaskStore.OWNER_SYSTEM, "SCHEDULE", true,
                scheduleKey, null, requestSha, null, METHOD_VERSION, SEARCH_VERSION, codeRevision, closedThrough,
                "QUEUED", hypothesisCount(request), properties.getMaxAttempts(), json(request), now);
        QuantFactorTaskStore.TaskRow task;
        try {
            task = store.insertTask(pending);
        } catch (DuplicateKeyException raced) {
            return null;
        }
        store.addEvent(task.id(), "SCHEDULED", "服务器按已收盘时间桶创建因子搜索任务。", null, now);
        return task;
    }

    ObjectNode normalizeRequest(JsonNode body) {
        if (body == null || !body.isObject()) throw invalid("请求体必须是因子搜索参数对象。");
        for (Iterator<String> names = body.fieldNames(); names.hasNext(); ) {
            String name = names.next();
            if (!ALLOWED_FIELDS.contains(name)) throw invalid("请求包含未允许的字段：" + name);
        }
        var instruments = new LinkedHashSet<String>();
        JsonNode ids = body.has("instIds") ? body.path("instIds") : null;
        if (ids == null) {
            for (String value : properties.getDefaultInstruments().split(",")) {
                String trimmed = value.trim();
                if (!trimmed.isEmpty()) {
                    if (!QuantInstruments.swap(trimmed) || !instruments.add(trimmed)) {
                        throw invalid("默认合约配置包含无效或重复的 OKX USDT 永续合约。");
                    }
                }
            }
        } else {
            if (!ids.isArray() || ids.isEmpty() || ids.size() > 4) throw invalid("请选择 1 至 4 个永续合约。");
            for (JsonNode id : ids) {
                if (!id.isTextual() || !QuantInstruments.swap(id.textValue()) || !instruments.add(id.textValue())) {
                    throw invalid("请选择不同的有效 OKX USDT 永续合约。");
                }
            }
        }
        if (instruments.isEmpty() || instruments.size() > 4) throw invalid("请选择 1 至 4 个永续合约。");
        String bar = body.has("bar") ? body.path("bar").asText("") : properties.getDefaultBar();
        if (QuantBacktestRequest.intervalMillis(bar) == null) throw invalid("因子扫描周期仅支持 15m、1H、4H。");
        int bars = body.has("bars") ? integer(body.path("bars")) : properties.getDefaultBars();
        int horizon = body.has("horizon") ? integer(body.path("horizon")) : properties.getDefaultHorizon();
        if (bars < 300 || bars > 600) throw invalid("K 线根数应为 300 至 600。");
        if (!Set.of(1, 3, 6).contains(horizon)) throw invalid("观察期应为 1、3 或 6 根 K 线。");
        ObjectNode normalized = mapper.createObjectNode();
        ArrayNode array = normalized.putArray("instIds");
        for (String instrument : instruments) array.add(instrument);
        normalized.put("bar", bar).put("bars", bars).put("horizon", horizon);
        return normalized;
    }

    int hypothesisCount(JsonNode request) {
        return FORMULAS.size() * request.path("instIds").size() * 2;
    }

    List<Hypothesis> hypotheses(QuantFactorTaskStore.TaskRow task, String inputSha256) {
        ObjectNode request;
        try {
            request = (ObjectNode) mapper.readTree(task.requestJson());
        } catch (Exception failure) {
            throw new IllegalStateException("任务请求 JSON 无法解析。", failure);
        }
        int horizon = request.path("horizon").asInt();
        String bar = request.path("bar").asText();
        var result = new ArrayList<Hypothesis>();
        for (String formula : FORMULAS) {
            for (int direction : List.of(1, -1)) {
                for (JsonNode inst : request.path("instIds")) {
                    String instId = inst.asText();
                    String hypothesisKey = formula + ":1:" + LOOKBACK_BARS + ":" + direction + ":"
                            + COST_BPS + ":" + instId + ":" + bar + ":" + horizon + ":"
                            + task.methodVersion() + ":" + task.searchVersion();
                    String rawMetricsKey = sha256(inputSha256 + "|" + hypothesisKey);
                    String evaluationKey = evaluationKey(inputSha256, hypothesisKey, task.progressTotal());
                    result.add(new Hypothesis(formula, 1, LOOKBACK_BARS, direction, COST_BPS,
                            FORMULAS_V2.get(formula), instId, bar, horizon, hypothesisKey, rawMetricsKey,
                            evaluationKey, "QuantTradingService.confirmedWindow / closed candles",
                            "USDT_PERPETUAL",
                            "forward_log_return_" + horizon + "_bars",
                            INVALIDATION));
                }
            }
        }
        return List.copyOf(result);
    }

    int effectiveMaxHypotheses() {
        return Math.min(properties.getMaxHypotheses(), 24);
    }

    static String evaluationKey(String inputSha256, String hypothesisKey, int familySize) {
        String selection = "selection:familySize=" + familySize + ";alpha=" + Double.toHexString(ALPHA)
                + ";decisionPolicy=" + DECISION_POLICY_VERSION;
        return sha256(inputSha256 + "|" + hypothesisKey + "|" + selection);
    }

    String taskPlanSha(QuantFactorTaskStore.TaskRow task, String inputSha256,
                       List<Hypothesis> hypotheses) {
        ObjectNode plan = mapper.createObjectNode();
        plan.put("type", "factor_task_plan_v2");
        plan.put("inputSha256", inputSha256);
        plan.put("methodVersion", task.methodVersion());
        plan.put("searchVersion", task.searchVersion());
        plan.put("codeRevision", task.codeRevision());
        plan.put("familySize", task.progressTotal());
        plan.put("alpha", ALPHA);
        plan.put("decisionPolicyVersion", DECISION_POLICY_VERSION);
        plan.put("bucketRule", BUCKET_RULE);
        plan.put("minimumSelectionSamples", MIN_SELECTION_SAMPLES);
        plan.put("costBps", COST_BPS);
        ArrayNode rows = plan.putArray("hypotheses");
        for (var hypothesis : hypotheses) {
            ObjectNode row = rows.addObject();
            row.put("hypothesisKey", hypothesis.hypothesisKey());
            row.put("rawMetricsKey", hypothesis.rawMetricsKey());
            row.put("evaluationKey", hypothesis.evaluationKey());
        }
        return canonicalSha(plan);
    }

    String requestSha(JsonNode request) {
        return sha256(json(request));
    }

    String canonicalSha(JsonNode value) {
        return sha256(json(sortFields(value)));
    }

    ObjectNode summaryObject(QuantFactorTaskStore.TaskRow task) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", task.id());
        node.put("owner", task.ownerId());
        node.put("triggerType", task.triggerType());
        node.put("status", task.status());
        node.put("enabled", task.enabled());
        if (task.idempotencyKey() == null) node.putNull("idempotencyKey");
        else node.put("idempotencyKey", task.idempotencyKey());
        node.put("inputSha256", task.inputSha256());
        node.put("requestSha256", task.requestSha256());
        node.put("planSha256", task.planSha256());
        node.put("methodVersion", task.methodVersion());
        node.put("searchVersion", task.searchVersion());
        node.put("codeRevision", task.codeRevision());
        if (task.closedThrough() == null) node.putNull("closedThrough"); else node.put("closedThrough", task.closedThrough());
        node.set("request", parseOrNull(task.requestJson()));
        ObjectNode progress = node.putObject("progress");
        progress.put("completed", task.progressCompleted());
        progress.put("total", task.progressTotal());
        putInstant(node, "createdAt", task.createdAtMs());
        putInstant(node, "startedAt", task.startedAtMs());
        putInstant(node, "finishedAt", task.finishedAtMs());
        if (task.failureCode() == null) node.putNull("failureCode"); else node.put("failureCode", task.failureCode());
        if (task.failureReason() == null) node.putNull("failureReason"); else node.put("failureReason", task.failureReason());
        node.put("attempt", task.attempt());
        node.put("maxAttempts", task.maxAttempts());
        node.put("cancelRequested", task.cancelRequested());
        if (task.scheduleKey() == null) node.putNull("scheduleKey"); else node.put("scheduleKey", task.scheduleKey());
        return node;
    }

    private ObjectNode summary(QuantFactorTaskStore.TaskRow task) {
        return summaryObject(task);
    }

    ObjectNode trialJson(QuantFactorTaskStore.TrialRow trial) {
        ObjectNode node = mapper.createObjectNode();
        node.put("trialOrder", trial.trialOrder());
        node.put("evaluationKey", trial.evaluationKey());
        node.put("hypothesisKey", trial.hypothesisKey());
        node.put("formulaId", trial.formulaId());
        node.put("formulaVersion", trial.formulaVersion());
        node.put("formula", trial.formulaExpression());
        node.put("lookbackBars", trial.lookbackBars());
        node.put("direction", trial.direction());
        node.put("costBps", trial.costBps());
        node.put("instId", trial.instId());
        node.put("source", trial.source());
        node.put("applicableMarket", trial.applicableMarket());
        node.put("predictionTarget", trial.predictionTarget());
        node.put("status", trial.status());
        node.put("stage", trial.stage());
        node.put("reason", trial.reason());
        if (trial.score() == null) node.putNull("score"); else node.put("score", trial.score());
        JsonNode evidence = parseOrNull(trial.resultJson());
        for (String field : List.of("rawMetricsKey", "selectionPolicy", "evidenceSummary",
                "independentHoldout", "evidenceUse")) {
            if (evidence.has(field)) node.set(field, evidence.get(field));
        }
        JsonNode pValue = evidence.path("pValue");
        JsonNode adjusted = evidence.path("adjustedPValue");
        JsonNode development = evidence.path("development");
        JsonNode holdout = evidence.path("holdout");
        if (pValue.isNumber()) node.set("pValue", pValue); else node.putNull("pValue");
        if (adjusted.isNumber()) node.set("adjustedPValue", adjusted); else node.putNull("adjustedPValue");
        if (development.isObject()) node.set("development", development); else node.putNull("development");
        if (holdout.isObject()) node.set("holdout", holdout); else node.putNull("holdout");
        JsonNode contribution = evidence.has("costAdjustedContribution")
                ? evidence.get("costAdjustedContribution") : parseOrNull(trial.costContributionJson());
        node.set("costAdjustedContribution", contribution);
        node.put("duplicateRelationship", trial.duplicateRelationship());
        node.put("duplicateOf", trial.duplicateRelationship());
        node.put("invalidationCondition", trial.invalidationCondition());
        node.set("result", evidence);
        return node;
    }

    private ObjectNode eventJson(QuantFactorTaskStore.EventRow event) {
        ObjectNode node = mapper.createObjectNode();
        node.put("sequence", event.sequenceNo());
        node.put("kind", event.kind());
        node.put("type", event.kind());
        node.put("message", event.message());
        putInstant(node, "at", event.atMs());
        node.set("payload", parseOrNull(event.payloadJson()));
        return node;
    }

    private QuantFactorTaskStore.TaskRow readable(String ownerId, String id) {
        var task = requireTask(id);
        if (!task.ownerId().equals(ownerId) && !QuantFactorTaskStore.OWNER_SYSTEM.equals(task.ownerId())) {
            throw forbidden("无权读取该研究任务。");
        }
        return task;
    }

    private static boolean manageable(String ownerId, String taskOwnerId) {
        return taskOwnerId.equals(ownerId) || QuantFactorTaskStore.OWNER_SYSTEM.equals(taskOwnerId);
    }

    private QuantFactorTaskStore.TaskRow requireTask(String id) {
        if (id == null || id.isBlank()) throw invalid("缺少任务编号。");
        return store.findTask(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "研究任务不存在。"));
    }

    private JsonNode idempotentExisting(QuantFactorTaskStore.TaskRow task, String requestSha) {
        if (!task.requestSha256().equals(requestSha)) {
            throw conflict("同一幂等键已用于不同的因子搜索请求。");
        }
        return summary(task);
    }

    private String normalizeType(String type) {
        if (type == null || type.isBlank()) return TYPE_FACTOR_SCAN;
        if (!TYPE_FACTOR_SCAN.equals(type)) throw invalid("仅支持 FACTOR_SCAN 任务类型。");
        return type;
    }

    private String validateIdempotencyKey(String value) {
        if (value == null || value.length() < 8 || value.length() > 128 || value.chars().anyMatch(ch -> ch < 0x20 || ch == 0x7f)) {
            throw invalid("Idempotency-Key 应为 8 至 128 个可打印字符。");
        }
        return value;
    }

    private void requireEnabled() {
        if (!properties.isEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "因子自动挖掘任务当前已关闭。");
        }
    }

    String json(JsonNode value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception failure) {
            throw new IllegalStateException("JSON 序列化失败。", failure);
        }
    }

    JsonNode parseOrNull(String value) {
        if (value == null || value.isBlank()) return mapper.nullNode();
        try {
            return mapper.readTree(value);
        } catch (Exception failure) {
            return mapper.getNodeFactory().textNode(value);
        }
    }

    private JsonNode sortFields(JsonNode value) {
        if (value == null || value.isNull()) return mapper.nullNode();
        if (value.isObject()) {
            var names = new ArrayList<String>();
            value.fieldNames().forEachRemaining(names::add);
            names.sort(String::compareTo);
            ObjectNode sorted = mapper.createObjectNode();
            for (String name : names) sorted.set(name, sortFields(value.get(name)));
            return sorted;
        }
        if (value.isArray()) {
            ArrayNode array = mapper.createArrayNode();
            value.forEach(item -> array.add(sortFields(item)));
            return array;
        }
        return value.deepCopy();
    }

    private static int integer(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() ? value.intValue() : -1;
    }

    private static void putInstant(ObjectNode node, String field, Long epochMs) {
        if (epochMs == null) node.putNull(field); else node.put(field, Instant.ofEpochMilli(epochMs).toString());
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static ResponseStatusException invalid(String detail) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail);
    }

    private static ResponseStatusException forbidden(String detail) {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, detail);
    }

    private static ResponseStatusException conflict(String detail) {
        return new ResponseStatusException(HttpStatus.CONFLICT, detail);
    }
}
