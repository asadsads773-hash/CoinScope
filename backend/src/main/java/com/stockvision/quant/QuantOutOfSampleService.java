package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.crypto.Candle;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Durable item-26 orchestration. Holdout bars are loaded only by an explicit reveal. */
@Service
public class QuantOutOfSampleService {
    private static final Set<String> CREATE_FIELDS = Set.of(
            "idempotencyKey", "templateId", "instId", "bar", "warmupBars",
            "initialTrainBars", "validationBars", "validationFolds", "embargoBars",
            "labelHorizonBars", "holdoutBars", "costs", "anchorEndMs", "observationType");
    private static final Set<String> COST_FIELDS = Set.of(
            "capital", "rate", "slippageBps", "unitVolume");
    private static final int MAX_BARS = 3000;

    private final QuantTradingService history;
    private final OKXDemoGateway market;
    private final QuantServiceClient runtime;
    private final QuantTradingService marketData;
    private final QuantOutOfSampleRepository repository;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final boolean enabled;

    @Autowired
    public QuantOutOfSampleService(QuantTradingService history, OKXDemoGateway market,
            QuantServiceClient runtime, QuantOutOfSampleRepository repository,
            ObjectMapper mapper, @Value("${coinscope.out-of-sample.enabled:false}") boolean enabled) {
        this(history, market, runtime, history, repository, mapper, Clock.systemUTC(), enabled);
    }

    QuantOutOfSampleService(QuantTradingService history, OKXDemoGateway market,
            QuantServiceClient runtime, QuantOutOfSampleRepository repository,
            ObjectMapper mapper, Clock clock, boolean enabled) {
        this(history, market, runtime, history, repository, mapper, clock, enabled);
    }

    QuantOutOfSampleService(QuantTradingService history, OKXDemoGateway market,
            QuantServiceClient runtime, QuantTradingService marketData,
            QuantOutOfSampleRepository repository, ObjectMapper mapper, Clock clock, boolean enabled) {
        this.history = history;
        this.market = market;
        this.runtime = runtime;
        this.marketData = marketData;
        this.repository = repository;
        this.mapper = mapper;
        this.clock = clock;
        this.enabled = enabled;
    }

    public JsonNode list(String ownerAccountId) {
        if (!enabled) return mapper.createObjectNode().put("enabled", false).set("tasks", mapper.createArrayNode());
        repository.recoverExpired(clock.millis());
        ObjectNode result = mapper.createObjectNode().put("enabled", true);
        ArrayNode tasks = result.putArray("tasks");
        for (var task : repository.listTasks(requireOwner(ownerAccountId))) tasks.add(snapshot(task, null));
        return result;
    }

    public JsonNode get(String ownerAccountId, String taskId) {
        requireEnabled();
        repository.recoverExpired(clock.millis());
        return snapshot(ownedTask(ownerAccountId, taskId), null);
    }

    public JsonNode events(String ownerAccountId, String taskId) {
        requireEnabled();
        repository.recoverExpired(clock.millis());
        var task = ownedTask(ownerAccountId, taskId);
        ObjectNode result = mapper.createObjectNode().put("taskId", task.taskId());
        ArrayNode events = result.putArray("events");
        repository.listEvents(task.taskId()).forEach(event -> events.add(eventNode(event)));
        return result;
    }

    public JsonNode create(String ownerAccountId, String actor, JsonNode input) {
        requireEnabled();
        requireOwner(ownerAccountId);
        if (input == null || !input.isObject()) throw bad("样本外任务请求必须为 JSON 对象。");
        input.fieldNames().forEachRemaining(key -> {
            if (!CREATE_FIELDS.contains(key)) throw bad("不支持的样本外任务字段：" + key + "。");
        });
        String idempotencyKey = text(input, "idempotencyKey", 1, 128);
        String templateId = text(input, "templateId", 1, 64);
        String instId = text(input, "instId", 1, 64);
        String bar = text(input, "bar", 1, 8);
        Long intervalMillis = QuantBacktestRequest.intervalMillis(bar);
        if (intervalMillis == null) throw bad("样本外验证仅支持 15m、1H、4H。");
        String dataset = QuantOutOfSampleSupport.DATASET;
        String requestedObservationType = input.has("observationType")
                ? text(input, "observationType", 1, 32) : null;
        int warmup = integer(input, "warmupBars", 0, 2000);
        int initial = integer(input, "initialTrainBars", 301, MAX_BARS);
        int validation = integer(input, "validationBars", 301, MAX_BARS);
        int folds = integer(input, "validationFolds", 2, 12);
        int embargo = integer(input, "embargoBars", 1, 1000);
        int horizon = integer(input, "labelHorizonBars", 1, 20);
        int holdout = integer(input, "holdoutBars", 301, MAX_BARS);
        int minimumWindow = 300 + horizon;
        if (initial < minimumWindow || validation < minimumWindow || holdout < minimumWindow) {
            throw bad("训练、每个滚动验证窗口和最终保留期都必须提供至少 300 个标签完整样本。");
        }
        if (embargo < horizon) throw bad("间隔根数不得小于标签跨度，避免标签跨界。");
        if (warmup < QuantBacktestRequest.warmupBars(templateId, bar)) {
            throw bad("预热根数不得小于当前策略版本要求。");
        }
        JsonNode costs = input.get("costs");
        if (costs == null || !costs.isObject() || costs.size() != COST_FIELDS.size()) {
            throw bad("成本与数量假设字段不完整。");
        }
        costs.fieldNames().forEachRemaining(key -> {
            if (!COST_FIELDS.contains(key)) throw bad("不支持的成本字段：" + key + "。");
        });
        validateStrategy(templateId, instId, bar, warmup, costs);
        long currentBoundary = Math.floorDiv(clock.millis(), intervalMillis) * intervalMillis;
        long anchor = input.has("anchorEndMs") ? integral(input, "anchorEndMs", 1, 10_000_000_000_000_000L)
                : currentBoundary;
        if (anchor % intervalMillis != 0) {
            throw bad("数据截止时间必须与所选周期对齐。");
        }
        boolean forward = anchor > currentBoundary;
        String observationType = requestedObservationType;
        if (observationType != null && !QuantOutOfSampleSupport.HISTORICAL_BLIND.equals(observationType)
                && !QuantOutOfSampleSupport.PREREGISTERED_FORWARD.equals(observationType)) {
            throw bad("观察类型只能是 HISTORICAL_BLIND 或 PREREGISTERED_FORWARD。");
        }
        if (QuantOutOfSampleSupport.HISTORICAL_BLIND.equals(observationType) && forward) {
            throw bad("历史盲测的截止时间必须已经收盘；未来窗口必须登记为预注册前向观察。");
        }
        if (QuantOutOfSampleSupport.PREREGISTERED_FORWARD.equals(observationType) && !forward) {
            throw bad("预注册前向观察必须在结果窗口结束前登记。");
        }
        if (observationType == null) {
            observationType = forward ? QuantOutOfSampleSupport.PREREGISTERED_FORWARD
                    : QuantOutOfSampleSupport.HISTORICAL_BLIND;
        }
        int devBars = initial + folds * (embargo + validation) + embargo;
        long pointCount = (long) warmup + devBars + holdout;
        if (pointCount > MAX_BARS) {
            throw bad("完整数据边界需要 " + pointCount + " 根 K 线，超过单次上限 3,000 根。");
        }
        long holdoutEnd = anchor;
        long holdoutStart = holdoutEnd - (long) holdout * intervalMillis;
        long trainStart = holdoutStart - (long) devBars * intervalMillis;
        long developmentEnd = holdoutStart - (long) embargo * intervalMillis;
        long inputStart = trainStart - (long) warmup * intervalMillis;
        ObjectNode plan = mapper.createObjectNode()
                .put("schemaVersion", 2).put("algorithmVersion", QuantOutOfSampleSupport.ALGORITHM_VERSION)
                .put("dataset", dataset).put("observationType", observationType)
                .put("templateId", templateId).put("instId", instId).put("bar", bar)
                .put("warmupBars", warmup).put("initialTrainBars", initial)
                .put("validationBars", validation).put("validationFolds", folds)
                .put("embargoBars", embargo).put("labelHorizonBars", horizon)
                .put("holdoutBars", holdout).put("inputStartMs", inputStart)
                .put("trainStartMs", trainStart).put("developmentEndMs", developmentEnd)
                .put("holdoutStartMs", holdoutStart).put("holdoutEndMs", holdoutEnd);
        ObjectNode planCosts = plan.putObject("costs");
        planCosts.put("capital", decimalText(costs.get("capital")));
        planCosts.put("rate", decimalText(costs.get("rate")));
        planCosts.put("slippageBps", decimalText(costs.get("slippageBps")));
        planCosts.put("unitVolume", decimalText(costs.get("unitVolume")));
        JsonNode instrument = market.instrument(instId);
        validateInstrument(instId, instrument);
        JsonNode catalog = runtime.templates();
        ObjectNode executionLock = executionLock(plan, instrument, catalog);
        String executionLockDigest = QuantOutOfSampleSupport.digest(executionLock, mapper);
        plan.set("executionLock", executionLock);
        plan.put("executionLockDigest", executionLockDigest);
        String planDigest = QuantOutOfSampleSupport.digest(plan, mapper);
        String holdoutKey = holdoutDigest(plan);
        plan.put("planDigest", planDigest).put("holdoutKey", holdoutKey);
        long now = clock.millis();
        var candidate = new QuantOutOfSampleRepository.Task(
                UUID.randomUUID().toString(), ownerAccountId, actor.trim(), idempotencyKey,
                planDigest, planDigest, holdoutKey, templateId, instId, bar,
                json(plan), "REGISTERED", true, null, null, now, now, null);
        var stored = repository.insertTask(candidate);
        if (!stored.requestDigest().equals(planDigest)) {
            throw conflict("相同幂等键已用于不同的样本外计划。");
        }
        if (stored.taskId().equals(candidate.taskId())) {
            repository.appendEvent(stored.taskId(), "PLAN_LOCKED", actor, null, now,
                    json(mapper.createObjectNode().put("planDigest", planDigest)
                            .put("holdoutKey", holdoutKey)));
        }
        return snapshot(stored, null);
    }

    public JsonNode run(String ownerAccountId, String actor, String taskId, JsonNode input) {
        requireEnabled();
        var task = ownedTask(ownerAccountId, taskId);
        if (!task.enabled()) throw conflict("该样本外任务已停用，不能再运行。");
        if ("NEEDS_PLAN_REBUILD".equals(task.status())) {
            throw conflict("该任务的合约规格、代码版本或执行口径已变化，需要新建计划后重试。");
        }
        if (input == null || !input.isObject() || input.size() != 1 || !input.has("candidates")) {
            throw bad("运行请求只允许提供 candidates 参数候选数组。");
        }
        var candidates = parseCandidates(task, input.get("candidates"));
        long now = clock.millis();
        JsonNode plan = read(task.planJson());
        String plannedLockDigest = plan.path("executionLockDigest").asText();
        if (!repository.claimRun(task.taskId(), ownerAccountId, now)) {
            throw conflict("该样本外任务已有运行中的版本。");
        }
        int versionNumber = repository.nextVersion(task.taskId());
        String candidateDigest = candidates.digest();
        repository.insertVersion(new QuantOutOfSampleRepository.Version(
                task.taskId(), versionNumber, null, "RUNNING", candidateDigest, null, null,
                null, null, null, plannedLockDigest, null, now, now));
        repository.appendEvent(task.taskId(), "DEVELOPMENT_STARTED", actor, versionNumber, now,
                json(mapper.createObjectNode().put("candidateDigest", candidateDigest)));
        try {
            JsonNode instrument = market.instrument(task.instId());
            validateInstrument(task.instId(), instrument);
            JsonNode currentLock = executionLock(plan, instrument, runtime.templates());
            String currentLockDigest = QuantOutOfSampleSupport.digest(currentLock, mapper);
            if (!plannedLockDigest.equals(currentLockDigest)
                    || !plan.path("executionLock").equals(currentLock)) {
                return persistDevelopmentRebuild(task, actor, versionNumber,
                        "合约规格、策略代码版本、引擎或执行口径已变化，需要重建方案；不能更新本次摘要继续。",
                        now, plannedLockDigest, currentLockDigest);
            }
            long interval = QuantBacktestRequest.intervalMillis(task.bar());
            List<Candle> candles = history.confirmedWindow(task.instId(), task.bar(),
                    plan.path("inputStartMs").asLong(), plan.path("developmentEndMs").asLong());
            long required = plan.path("warmupBars").asLong()
                    + (plan.path("developmentEndMs").asLong() - plan.path("trainStartMs").asLong()) / interval;
            if (candles.size() != required) {
                throw dataMissing("开发窗合格 K 线不足：需要 " + required + " 根，实际 " + candles.size() + " 根。");
            }
            String dataDigest = QuantOutOfSampleSupport.candlesDigest(candles, mapper);
            String contractDigest = QuantOutOfSampleSupport.instrumentDigest(instrument, mapper);
            ObjectNode payload = developmentPayload(task, plan, instrument, candles,
                    candidates.node(), dataDigest, contractDigest);
            JsonNode raw = runtime.outOfSample(payload);
            if (raw == null || !raw.isObject()) throw upstream("量化服务返回了无效样本外结果。");
            if (!"READY_FOR_HOLDOUT".equals(raw.path("status").asText())
                    && !"WAITING_FOR_NEW_SAMPLE".equals(raw.path("status").asText())) {
                throw upstream("量化服务返回了未知样本外状态。");
            }
            if (!task.planDigest().equals(raw.path("planDigest").asText())
                    || !task.holdoutKey().equals(raw.path("holdoutKey").asText())) {
                throw upstream("量化服务返回的样本外计划或保留期标识不匹配。");
            }
            if (!QuantOutOfSampleSupport.ALGORITHM_VERSION.equals(raw.path("algorithmVersion").asText())
                    || !plannedLockDigest.equals(raw.path("executionLockDigest").asText())
                    || !plan.path("executionLock").equals(raw.path("executionLock"))
                    || !QuantOutOfSampleSupport.EVIDENCE_VERSION.equals(raw.path("evidenceVersion").asText())) {
                throw upstream("量化服务返回的算法、执行锁或证据版本不匹配。");
            }
            if ("WAITING_FOR_NEW_SAMPLE".equals(raw.path("status").asText())) {
                return persistWaiting(task, actor, versionNumber, raw, now);
            }
            String parameterDigest = digestText(raw, "parameterDigest");
            String versionKey = textValue(raw, "version", 8, 64);
            JsonNode parameters = raw.get("selectedParameters");
            JsonNode standardization = raw.get("standardization");
            boolean selectedWasCandidate = false;
            for (JsonNode digest : candidates.digests()) {
                if (parameterDigest.equals(digest.asText())) selectedWasCandidate = true;
            }
            if (!selectedWasCandidate) throw upstream("样本外结果选择的参数不在冻结候选集合中。");
            if (parameters == null || !parameters.isObject()
                    || standardization == null || !standardization.isObject())
                throw upstream("样本外结果缺少冻结参数或标准化证据。");
            if (!raw.path("folds").isArray() || raw.path("folds").isEmpty())
                throw upstream("样本外结果缺少滚动验证折叠。");
            if (!"SEALED".equals(raw.path("holdout").path("state").asText())
                    || !raw.path("holdout").path("result").isNull()
                    || !raw.path("holdout").path("inputDigest").isNull())
                throw upstream("样本外结果未保持最终保留期封存状态。");
            String expectedInput = QuantOutOfSampleSupport.inputDigest(
                    "development", task.planDigest(), candidateDigest, dataDigest, contractDigest, mapper);
            if (!expectedInput.equals(raw.path("inputDigest").asText())) {
                throw upstream("量化服务返回的开发输入摘要不匹配。");
            }
            String resultDigest = QuantOutOfSampleSupport.digest(raw, mapper);
            repository.completeVersion(task.taskId(), versionNumber, versionKey, "READY_FOR_HOLDOUT",
                    parameterDigest, expectedInput, json(parameters), json(raw), resultDigest, now);
            repository.setTaskStatus(task.taskId(), "READY_FOR_HOLDOUT", versionNumber, null, now);
            repository.appendEvent(task.taskId(), "DEVELOPMENT_COMPLETED", actor, versionNumber, now,
                    json(mapper.createObjectNode().put("version", versionKey)
                            .put("inputDigest", expectedInput).put("parameterDigest", parameterDigest)
                            .put("resultDigest", resultDigest)
                            .put("executionLockDigest", plannedLockDigest)));
            repository.appendEvent(task.taskId(), "VERSION_FROZEN", actor, versionNumber, now,
                    json(mapper.createObjectNode().put("version", versionKey)
                            .put("parameterDigest", parameterDigest).put("holdoutState", "SEALED")
                            .put("executionLockDigest", plannedLockDigest)
                            .put("observationType", plan.path("observationType").asText())));
            return snapshot(repository.findTask(task.taskId()).orElseThrow(), null);
        } catch (RuntimeException failure) {
            if (needsPlanRebuild(failure)) {
                return persistDevelopmentRebuild(task, actor, versionNumber, safeReason(failure),
                        now, plannedLockDigest, null);
            }
            return persistDevelopmentFailure(task, actor, versionNumber, failure, now);
        }
    }

    public JsonNode holdout(String ownerAccountId, String actor, String taskId, JsonNode input) {
        requireEnabled();
        repository.recoverExpired(clock.millis());
        var task = ownedTask(ownerAccountId, taskId);
        if (!task.enabled()) throw conflict("该样本外任务已停用，不能查看最终保留期。");
        Integer requestedVersion = null;
        if (input != null && (!input.isObject() || input.size() > 1
                || input.has("version") && !input.path("version").isIntegralNumber())) {
            throw bad("保留期查看请求只能包含整数 version。");
        }
        if (input != null && input.has("version")) requestedVersion = input.path("version").asInt();
        int versionNumber = requestedVersion == null
                ? (task.latestVersion() == null ? 0 : task.latestVersion()) : requestedVersion;
        var version = repository.findVersion(task.taskId(), versionNumber)
                .orElseThrow(() -> notFound("样本外版本不存在。"));
        if (!"READY_FOR_HOLDOUT".equals(version.status())) {
            throw conflict("当前版本尚未完成滚动验证，不能查看最终保留期。");
        }
        long now = clock.millis();
        Optional<QuantOutOfSampleRepository.Claim> existing = repository.findClaim(task.holdoutKey());
        if (existing.isPresent()) {
            var claim = existing.get();
            if (claim.taskId().equals(task.taskId())
                    && claim.versionNumber() == version.versionNumber()
                    && "COMPLETED".equals(claim.status())) {
                repository.appendEvent(task.taskId(), "REPEATED_CACHED_VIEW", actor,
                        version.versionNumber(), now, json(mapper.createObjectNode()
                                .put("holdoutKey", task.holdoutKey()).put("independent", false)
                                .put("cachedFromVersion", version.versionNumber())));
                return snapshot(task, "REPEATED_CACHED_VIEW");
            }
            if (!(claim.taskId().equals(task.taskId())
                    && claim.versionNumber() == version.versionNumber()
                    && "WAITING_FOR_DATA".equals(claim.status()))) {
                String reason = claim.taskId().equals(task.taskId())
                        ? "该保留窗口已经打开、正在查看、已中断或已失败消耗，不能重标为独立新样本；请取得新样本。"
                        : "该保留窗口已被其他任务登记、查看或占用，不能重标为独立新样本；请取得新样本。";
                repository.appendEvent(task.taskId(), "HOLDOUT_REFUSED_ALREADY_VIEWED",
                        actor, version.versionNumber(), now, json(mapper.createObjectNode()
                                .put("holdoutKey", task.holdoutKey())
                                .put("claimStatus", claim.status()).put("independent", false)
                                .put("reason", reason)));
                throw conflict(reason);
            }
        }
        JsonNode plan = read(task.planJson());
        String plannedLockDigest = plan.path("executionLockDigest").asText();
        JsonNode instrument = market.instrument(task.instId());
        validateInstrument(task.instId(), instrument);
        JsonNode currentLock = executionLock(plan, instrument, runtime.templates());
        String currentLockDigest = QuantOutOfSampleSupport.digest(currentLock, mapper);
        if (!plannedLockDigest.equals(currentLockDigest)
                || !plan.path("executionLock").equals(currentLock)
                || !plannedLockDigest.equals(version.executionLockDigest())) {
            String reason = "合约规格、策略代码版本、引擎或执行口径与冻结版本不一致，需要重建方案；不得更新本次摘要通过。";
            repository.setTaskStatus(task.taskId(), "NEEDS_PLAN_REBUILD", versionNumber, reason, now);
            repository.appendEvent(task.taskId(), "EXECUTION_LOCK_CHANGED", actor, versionNumber,
                    now, json(mapper.createObjectNode().put("plannedExecutionLockDigest", plannedLockDigest)
                            .put("currentExecutionLockDigest", currentLockDigest)
                            .put("reason", reason).put("rebuildPlanRequired", true)));
            return snapshot(repository.findTask(task.taskId()).orElseThrow(), "NEEDS_PLAN_REBUILD");
        }
        long interval = QuantBacktestRequest.intervalMillis(task.bar());
        long inputStart = plan.path("holdoutStartMs").asLong()
                - plan.path("warmupBars").asLong() * interval;
        long holdoutEnd = plan.path("holdoutEndMs").asLong();
        long required = plan.path("warmupBars").asLong() + plan.path("holdoutBars").asLong();
        QuantTradingService.DatasetCoverage coverage;
        try {
            coverage = history.coverage(task.instId(), task.bar(), inputStart, holdoutEnd,
                    plan.path("dataset").asText());
        } catch (RuntimeException failure) {
            coverage = new QuantTradingService.DatasetCoverage(false, required, 0,
                    "保留期覆盖元数据暂不可读；没有打开或计算任何留出数据：" + safeReason(failure));
        }
        if (now < holdoutEnd || !coverage.complete()) {
            String reason = now < holdoutEnd
                    ? (QuantOutOfSampleSupport.PREREGISTERED_FORWARD.equals(plan.path("observationType").asText())
                            ? "预注册前向观察尚未到截止时间；没有打开或计算任何留出数据，可原版本重试。"
                            : "保留期尚未结束；没有打开或计算任何留出数据，可原版本重试。")
                    : (coverage.reason() == null || coverage.reason().isBlank()
                            ? "保留期数据未备齐；没有打开或计算任何留出数据，可原版本重试。"
                            : coverage.reason());
            return persistHoldoutWaiting(task, actor, version, plan, coverage, reason, now);
        }
        String claimToken = UUID.randomUUID().toString();
        String fingerprint = QuantOutOfSampleSupport.scopeDigest(plan.path("dataset").asText(),
                task.instId(), task.bar(), interval, mapper);
        var request = new QuantOutOfSampleRepository.ClaimRequest(task.holdoutKey(), fingerprint,
                task.taskId(), versionNumber, claimToken, plannedLockDigest, now, now + 30 * 60_000L);
        QuantOutOfSampleRepository.ClaimDecision decision = repository.reserveHoldout(request,
                plan.path("dataset").asText(), task.instId(), task.bar(), interval,
                plan.path("observationType").asText(), plan.path("holdoutStartMs").asLong(),
                holdoutEnd, plannedLockDigest, claimToken, now, now + 30 * 60_000L);
        if (!decision.reserved()) {
            String reason = "相同研究数据范围内已有相交的保留期已被揭示、正在查看或已消耗，拒绝独立标记。";
            repository.findClaim(task.holdoutKey()).ifPresent(current -> {
                if (current.taskId().equals(task.taskId())
                        && current.versionNumber() == versionNumber
                        && "WAITING_FOR_DATA".equals(current.status())) {
                    repository.markOverlapBlocked(task.holdoutKey(), reason, now);
                    repository.setTaskStatus(task.taskId(), "FAILED", versionNumber, reason, now);
                }
            });
            repository.appendEvent(task.taskId(), "HOLDOUT_REFUSED_ALREADY_VIEWED",
                    actor, versionNumber, now, json(mapper.createObjectNode()
                            .put("holdoutKey", task.holdoutKey()).put("independent", false)
                            .put("overlapTaskId", decision.overlap() == null ? null
                                    : decision.overlap().taskId())
                            .put("overlapStatus", decision.overlap() == null ? null
                                    : decision.overlap().status())
                            .put("reason", reason)));
            throw conflict(reason);
        }
        repository.appendEvent(task.taskId(), "HOLDOUT_VIEW_STARTED", actor, versionNumber, now,
                json(mapper.createObjectNode().put("holdoutKey", task.holdoutKey())
                        .put("claimToken", claimToken)
                        .put("observationType", plan.path("observationType").asText())
                        .put("noDataOpenedYet", true)));
        boolean opened = false;
        try {
            if (!repository.markClaimOpened(task.holdoutKey(), claimToken, now, now + 30 * 60_000L)) {
                throw conflict("保留期占用状态已变化，不能继续查看。");
            }
            opened = true;
            repository.appendEvent(task.taskId(), "HOLDOUT_SAMPLE_OPENED", actor, versionNumber,
                    now, json(mapper.createObjectNode().put("holdoutKey", task.holdoutKey())
                            .put("claimToken", claimToken)
                            .put("observationType", plan.path("observationType").asText())));
            var window = history.confirmedDatasetWindow(task.instId(), task.bar(),
                    inputStart, holdoutEnd, plan.path("dataset").asText());
            List<Candle> candles = window.candles();
            if (!plan.path("dataset").asText().equals(window.dataset()) || candles.size() != required) {
                throw dataMissing("最终保留期合格 K 线不足：需要 " + required + " 根，实际 " + candles.size() + " 根。");
            }
            String dataDigest = QuantOutOfSampleSupport.candlesDigest(candles, mapper);
            String contractDigest = QuantOutOfSampleSupport.instrumentDigest(instrument, mapper);
            JsonNode frozen = read(version.resultJson());
            ObjectNode payload = holdoutPayload(task, plan, instrument, candles, frozen,
                    version, dataDigest, contractDigest);
            JsonNode raw = runtime.outOfSample(payload);
            String expectedInput = QuantOutOfSampleSupport.inputDigest(
                    "holdout", task.planDigest(), version.parameterDigest(), dataDigest, contractDigest, mapper);
            if (raw == null || !raw.isObject() || !"COMPLETED".equals(raw.path("status").asText())
                    || !"holdout".equals(raw.path("mode").asText())
                    || !task.planDigest().equals(raw.path("planDigest").asText())
                    || !task.holdoutKey().equals(raw.path("holdoutKey").asText())
                    || !version.parameterDigest().equals(raw.path("parameterDigest").asText())
                    || !expectedInput.equals(raw.path("inputDigest").asText())
                    || !QuantOutOfSampleSupport.ALGORITHM_VERSION.equals(raw.path("algorithmVersion").asText())
                    || !plannedLockDigest.equals(raw.path("executionLockDigest").asText())
                    || !QuantOutOfSampleSupport.EVIDENCE_VERSION.equals(raw.path("evidenceVersion").asText())
                    || !plan.path("observationType").asText()
                            .equals(raw.path("holdout").path("observationType").asText())
                    || !raw.path("holdout").path("independent").asBoolean(false)
                    || !frozen.path("standardization").path("fitDigest").asText()
                            .equals(raw.path("holdout").path("standardizationApplied").path("frozenFitDigest").asText())) {
                throw upstream("量化服务返回的保留期结果与冻结版本、输入或标准化证据不匹配。");
            }
            String resultDigest = QuantOutOfSampleSupport.digest(raw, mapper);
            repository.completeClaim(task.holdoutKey(), expectedInput, json(raw), resultDigest, now);
            repository.setTaskStatus(task.taskId(), "COMPLETED", versionNumber, null, now);
            repository.appendEvent(task.taskId(), "HOLDOUT_VIEW_COMPLETED", actor, versionNumber, now,
                    json(mapper.createObjectNode().put("holdoutKey", task.holdoutKey())
                            .put("independent", true).put("inputDigest", expectedInput)
                            .put("resultDigest", resultDigest)
                            .put("evidenceVersion", QuantOutOfSampleSupport.EVIDENCE_VERSION)
                            .put("observationType", plan.path("observationType").asText())));
            return snapshot(repository.findTask(task.taskId()).orElseThrow(), "FIRST_INDEPENDENT_VIEW");
        } catch (RuntimeException failure) {
            String reason = safeReason(failure);
            repository.failClaim(task.holdoutKey(), reason, now);
            if (needsPlanRebuild(failure)) {
                repository.setTaskStatus(task.taskId(), "NEEDS_PLAN_REBUILD", versionNumber, reason, now);
                repository.appendEvent(task.taskId(), "EXECUTION_LOCK_CHANGED", actor, versionNumber,
                        now, json(mapper.createObjectNode().put("holdoutKey", task.holdoutKey())
                                .put("reason", reason).put("opened", opened).put("consumed", true)));
                return snapshot(repository.findTask(task.taskId()).orElseThrow(),
                        "NEEDS_PLAN_REBUILD_CONSUMED");
            }
            repository.setTaskStatus(task.taskId(), "FAILED", versionNumber, reason, now);
            repository.appendEvent(task.taskId(), "HOLDOUT_VIEW_FAILED", actor, versionNumber, now,
                    json(mapper.createObjectNode().put("holdoutKey", task.holdoutKey())
                            .put("reason", reason).put("opened", opened).put("consumed", true)));
            return snapshot(repository.findTask(task.taskId()).orElseThrow(), "FAILED_CONSUMED");
        }
    }

    public JsonNode disable(String ownerAccountId, String actor, String taskId) {
        requireEnabled();
        var task = ownedTask(ownerAccountId, taskId);
        if (task.enabled()) {
            long now = clock.millis();
            repository.disableTask(task.taskId(), ownerAccountId, now);
            repository.appendEvent(task.taskId(), "DISABLED", actor, null, now,
                    json(mapper.createObjectNode().put("previousStatus", task.status())));
            task = repository.findTask(task.taskId()).orElseThrow();
        }
        return snapshot(task, null);
    }

    private JsonNode persistWaiting(QuantOutOfSampleRepository.Task task, String actor,
            int versionNumber, JsonNode raw, long now) {
        String reason = raw.path("reason").asText("合格数据不足，请等待新样本。");
        repository.failVersion(task.taskId(), versionNumber, "WAITING_FOR_NEW_SAMPLE", reason, now);
        repository.setTaskStatus(task.taskId(), "WAITING_FOR_NEW_SAMPLE", versionNumber, reason, now);
        repository.appendEvent(task.taskId(), "DEVELOPMENT_WAITING_FOR_NEW_SAMPLE",
                actor, versionNumber, now, json(mapper.createObjectNode()
                        .put("requiredBars", raw.path("requiredBars").asLong())
                        .put("availableBars", raw.path("availableBars").asLong())
                        .put("reason", reason)));
        return snapshot(repository.findTask(task.taskId()).orElseThrow(), "WAITING_FOR_NEW_SAMPLE");
    }

    private JsonNode persistDevelopmentFailure(QuantOutOfSampleRepository.Task task, String actor,
            int versionNumber, RuntimeException failure, long now) {
        String reason = safeReason(failure);
        String status = missingData(failure) ? "WAITING_FOR_NEW_SAMPLE" : "FAILED";
        repository.failVersion(task.taskId(), versionNumber, status, reason, now);
        repository.setTaskStatus(task.taskId(), status, versionNumber, reason, now);
        repository.appendEvent(task.taskId(), missingData(failure)
                ? "DEVELOPMENT_WAITING_FOR_NEW_SAMPLE" : "DEVELOPMENT_FAILED",
                actor, versionNumber, now, json(mapper.createObjectNode().put("reason", reason)));
        return snapshot(repository.findTask(task.taskId()).orElseThrow(), status);
    }

    private JsonNode persistDevelopmentRebuild(QuantOutOfSampleRepository.Task task, String actor,
            int versionNumber, String reason, long now, String plannedLockDigest,
            String currentLockDigest) {
        repository.failVersion(task.taskId(), versionNumber, "NEEDS_PLAN_REBUILD", reason, now);
        repository.setTaskStatus(task.taskId(), "NEEDS_PLAN_REBUILD", versionNumber, reason, now);
        repository.appendEvent(task.taskId(), "EXECUTION_LOCK_CHANGED", actor, versionNumber, now,
                json(mapper.createObjectNode().put("plannedExecutionLockDigest", plannedLockDigest)
                        .put("currentExecutionLockDigest", currentLockDigest)
                        .put("reason", reason).put("rebuildPlanRequired", true)));
        return snapshot(repository.findTask(task.taskId()).orElseThrow(), "NEEDS_PLAN_REBUILD");
    }

    private JsonNode persistHoldoutWaiting(QuantOutOfSampleRepository.Task task, String actor,
            QuantOutOfSampleRepository.Version version, JsonNode plan,
            QuantTradingService.DatasetCoverage coverage, String reason, long now) {
        long interval = QuantBacktestRequest.intervalMillis(task.bar());
        String dataset = plan.path("dataset").asText();
        String fingerprint = QuantOutOfSampleSupport.scopeDigest(dataset, task.instId(),
                task.bar(), interval, mapper);
        String token = UUID.randomUUID().toString();
        var request = new QuantOutOfSampleRepository.ClaimRequest(task.holdoutKey(), fingerprint,
                task.taskId(), version.versionNumber(), token, plan.path("executionLockDigest").asText(),
                now, 0);
        QuantOutOfSampleRepository.ClaimDecision decision = repository.waitForHoldout(request,
                dataset, task.instId(), task.bar(), interval,
                plan.path("observationType").asText(), plan.path("holdoutStartMs").asLong(),
                plan.path("holdoutEndMs").asLong(), reason);
        if (decision.claim() == null || !decision.claim().taskId().equals(task.taskId())
                || decision.claim().versionNumber() != version.versionNumber()
                || !"WAITING_FOR_DATA".equals(decision.claim().status())) {
            throw conflict("该保留窗口已被其他任务登记或正在使用，不能重复标记为独立样本。");
        }
        repository.setTaskStatus(task.taskId(), "WAITING_FOR_DATA", version.versionNumber(),
                reason, now);
        repository.appendEvent(task.taskId(), "HOLDOUT_WAITING_FOR_DATA", actor,
                version.versionNumber(), now, json(mapper.createObjectNode()
                        .put("holdoutKey", task.holdoutKey())
                        .put("observationType", plan.path("observationType").asText())
                        .put("dataset", dataset)
                        .put("requiredBars", coverage.requiredBars())
                        .put("availableBars", coverage.availableBars())
                        .put("noHoldoutDataOpened", true)
                        .put("noHoldoutDataComputed", true)
                        .put("retryableSameVersion", true)
                        .put("reason", reason)));
        return snapshot(repository.findTask(task.taskId()).orElseThrow(), "WAITING_FOR_DATA");
    }

    private ObjectNode developmentPayload(QuantOutOfSampleRepository.Task task, JsonNode plan,
            JsonNode instrument, List<Candle> candles, JsonNode candidates,
            String dataDigest, String contractDigest) {
        ObjectNode payload = mapper.createObjectNode().put("mode", "development")
                .put("templateId", task.templateId()).put("instId", task.instId())
                .put("bar", task.bar()).put("bars", candles.size())
                .put("capital", new BigDecimal(plan.path("costs").path("capital").asText()))
                .put("rate", new BigDecimal(plan.path("costs").path("rate").asText()))
                .put("slippageBps", new BigDecimal(plan.path("costs").path("slippageBps").asText()))
                .put("unitVolume", new BigDecimal(plan.path("costs").path("unitVolume").asText()))
                .put("priceTick", instrument.path("tickSz").decimalValue())
                .set("plan", plan.deepCopy());
        payload.put("planDigest", task.planDigest()).put("holdoutKey", task.holdoutKey());
        payload.set("candidates", candidates.deepCopy());
        payload.put("dataDigest", dataDigest).put("instrumentDigest", contractDigest);
        payload.set("instrument", instrument.deepCopy());
        payload.setAll(QuantOutOfSampleSupport.candlesNode(candles, mapper));
        return payload;
    }

    private ObjectNode holdoutPayload(QuantOutOfSampleRepository.Task task, JsonNode plan,
            JsonNode instrument, List<Candle> candles, JsonNode frozen,
            QuantOutOfSampleRepository.Version version, String dataDigest, String contractDigest) {
        ObjectNode payload = mapper.createObjectNode().put("mode", "holdout")
                .put("templateId", task.templateId()).put("instId", task.instId())
                .put("bar", task.bar()).put("bars", candles.size())
                .put("capital", new BigDecimal(plan.path("costs").path("capital").asText()))
                .put("rate", new BigDecimal(plan.path("costs").path("rate").asText()))
                .put("slippageBps", new BigDecimal(plan.path("costs").path("slippageBps").asText()))
                .put("unitVolume", new BigDecimal(plan.path("costs").path("unitVolume").asText()))
                .put("priceTick", instrument.path("tickSz").decimalValue())
                .set("plan", plan.deepCopy());
        payload.put("planDigest", task.planDigest()).put("holdoutKey", task.holdoutKey());
        payload.set("parameters", frozen.path("selectedParameters").deepCopy());
        payload.put("parameterDigest", version.parameterDigest());
        payload.set("standardization", frozen.path("standardization").deepCopy());
        payload.put("dataDigest", dataDigest).put("instrumentDigest", contractDigest);
        payload.set("instrument", instrument.deepCopy());
        payload.setAll(QuantOutOfSampleSupport.candlesNode(candles, mapper));
        return payload;
    }

    private Candidates parseCandidates(QuantOutOfSampleRepository.Task task, JsonNode input) {
        if (!input.isArray() || input.isEmpty() || input.size() > 12) {
            throw bad("参数候选数量必须为 1 至 12 个。");
        }
        ArrayNode normalized = mapper.createArrayNode();
        ArrayNode digests = mapper.createArrayNode();
        Set<String> unique = new HashSet<>();
        JsonNode plan = read(task.planJson());
        for (int index = 0; index < input.size(); index++) {
            JsonNode item = input.get(index);
            if (!item.isObject() || item.size() != 1 || !item.has("parameters")
                    || !item.path("parameters").isObject()) {
                throw bad("第 " + (index + 1) + " 个参数候选格式无效。");
            }
            ObjectNode base = mapper.createObjectNode().put("templateId", task.templateId())
                    .put("instId", task.instId()).put("bar", task.bar())
                    .put("bars", MAX_BARS)
                    .put("capital", new BigDecimal(plan.path("costs").path("capital").asText()))
                    .put("rate", new BigDecimal(plan.path("costs").path("rate").asText()))
                    .put("slippageBps", new BigDecimal(plan.path("costs").path("slippageBps").asText()))
                    .put("unitVolume", new BigDecimal(plan.path("costs").path("unitVolume").asText()));
            base.set("parameters", item.path("parameters").deepCopy());
            QuantRobustnessRequest parsed = QuantRobustnessRequest.parse(base, mapper, BigDecimal.valueOf(200));
            QuantStrategyAvailability.requireSelectable(parsed.history());
            JsonNode parameters = parsed.history().payload().get("parameters");
            String digest = QuantOutOfSampleSupport.parameterDigest(parameters, mapper);
            if (!unique.add(digest)) throw bad("参数候选不得重复。");
            normalized.addObject().set("parameters", parameters.deepCopy());
            digests.add(digest);
        }
        return new Candidates(normalized, digests, QuantOutOfSampleSupport.digest(digests, mapper));
    }

    private void validateStrategy(String templateId, String instId, String bar, int warmup, JsonNode costs) {
        ObjectNode base = mapper.createObjectNode().put("templateId", templateId)
                .put("instId", instId).put("bar", bar).put("bars", MAX_BARS)
                .put("capital", costs.path("capital").decimalValue())
                .put("rate", costs.path("rate").decimalValue())
                .put("slippageBps", costs.path("slippageBps").decimalValue())
                .put("unitVolume", costs.path("unitVolume").decimalValue());
        QuantRobustnessRequest parsed;
        try {
            parsed = QuantRobustnessRequest.parse(base, mapper, BigDecimal.valueOf(200));
            QuantStrategyAvailability.requireSelectable(parsed.history());
        } catch (ResponseStatusException exception) {
            throw bad(safeReason(exception));
        }
        if (warmup < QuantBacktestRequest.warmupBars(parsed.history().templateId(), parsed.history().bar())) {
            throw bad("预热根数不得小于当前策略版本要求。");
        }
    }

    private ObjectNode snapshot(QuantOutOfSampleRepository.Task task, String disposition) {
        ObjectNode result = mapper.createObjectNode();
        result.put("taskId", task.taskId()).put("status", task.status())
                .put("taskEnabled", task.enabled()).put("createdBy", task.createdBy())
                .put("createdAtMs", task.createdAtMs()).put("updatedAtMs", task.updatedAtMs())
                .put("disabledAtMs", task.disabledAtMs()).put("planDigest", task.planDigest())
                .put("holdoutKey", task.holdoutKey()).put("latestVersion", task.latestVersion())
                .put("failureReason", task.failureReason());
        result.set("plan", read(task.planJson()));
        ArrayNode versions = result.putArray("versions");
        for (var version : repository.listVersions(task.taskId())) {
            ObjectNode item = versions.addObject().put("number", version.versionNumber())
                    .put("version", version.versionKey()).put("status", version.status())
                    .put("candidateDigest", version.candidateDigest())
                    .put("parameterDigest", version.parameterDigest())
                    .put("inputDigest", version.inputDigest())
                    .put("resultDigest", version.resultDigest())
                    .put("executionLockDigest", version.executionLockDigest())
                    .put("failureReason", version.failureReason())
                    .put("createdAtMs", version.createdAtMs()).put("updatedAtMs", version.updatedAtMs());
            if (version.parametersJson() != null) item.set("selectedParameters", read(version.parametersJson()));
            if (version.resultJson() != null) item.set("result", read(version.resultJson()));
        }
        ArrayNode log = result.putArray("viewLog");
        repository.listEvents(task.taskId()).forEach(event -> log.add(eventNode(event)));
        repository.findClaim(task.holdoutKey()).ifPresentOrElse(claim -> {
            ObjectNode holdout = result.putObject("holdout");
            holdout.put("status", claim.status()).put("taskId", claim.taskId())
                    .put("version", claim.versionNumber()).put("claimedAtMs", claim.claimedAtMs())
                    .put("claimToken", claim.claimToken())
                    .put("dataset", claim.dataset()).put("instId", claim.instId())
                    .put("bar", claim.bar()).put("intervalMs", claim.intervalMs())
                    .put("observationType", claim.observationType())
                    .put("windowStartMs", claim.windowStartMs())
                    .put("windowEndMs", claim.windowEndMs())
                    .put("executionLockDigest", claim.executionLockDigest())
                    .put("openedAtMs", claim.openedAtMs() == null ? null : Long.parseLong(claim.openedAtMs()))
                    .put("leaseExpiresAtMs", claim.leaseExpiresAtMs() == null ? null
                            : Long.parseLong(claim.leaseExpiresAtMs()))
                    .put("completedAtMs", claim.completedAtMs())
                    .put("inputDigest", claim.inputDigest()).put("resultDigest", claim.resultDigest())
                    .put("failureReason", claim.failureReason())
                    .put("retryable", "WAITING_FOR_DATA".equals(claim.status())
                            && claim.taskId().equals(task.taskId())
                            && "WAITING_FOR_DATA".equals(task.status()));
            if (claim.taskId().equals(task.taskId()) && "COMPLETED".equals(claim.status())
                    && claim.resultJson() != null) {
                holdout.set("result", read(claim.resultJson()));
            }
        }, () -> result.putObject("holdout").put("status", "UNSEEN"));
        if (disposition != null) result.put("viewDisposition", disposition);
        return result;
    }

    private ObjectNode eventNode(QuantOutOfSampleRepository.Event event) {
        ObjectNode item = mapper.createObjectNode().put("id", event.id())
                .put("eventType", event.eventType()).put("actor", event.actor())
                .put("version", event.versionNumber()).put("occurredAtMs", event.occurredAtMs());
        item.set("detail", event.detailJson() == null ? mapper.nullNode() : read(event.detailJson()));
        return item;
    }

    private QuantOutOfSampleRepository.Task ownedTask(String ownerAccountId, String taskId) {
        String owner = requireOwner(ownerAccountId);
        return repository.findTask(taskId).filter(task -> task.ownerAccountId().equals(owner))
                .orElseThrow(() -> notFound("样本外任务不存在或当前账号无权查看。"));
    }

    private static String requireOwner(String ownerAccountId) {
        if (ownerAccountId == null || ownerAccountId.isBlank() || ownerAccountId.length() > 128) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前会话缺少可用的操作员身份。");
        }
        return ownerAccountId;
    }

    private void requireEnabled() {
        if (!enabled) throw unavailable("样本外验证尚未启用，请先配置独立功能开关。");
    }

    private static String holdoutDigest(JsonNode plan) {
        ObjectNode basis = new ObjectMapper().createObjectNode();
        basis.put("schemaVersion", plan.path("schemaVersion").asInt())
                .put("dataset", plan.path("dataset").asText())
                .put("instId", plan.path("instId").asText()).put("bar", plan.path("bar").asText())
                .put("intervalMs", QuantBacktestRequest.intervalMillis(plan.path("bar").asText()))
                .put("holdoutStartMs", plan.path("holdoutStartMs").asLong())
                .put("holdoutEndMs", plan.path("holdoutEndMs").asLong())
                .put("observationType", plan.path("observationType").asText());
        return QuantOutOfSampleSupport.digest(basis, new ObjectMapper());
    }

    private ObjectNode executionLock(JsonNode plan, JsonNode instrument, JsonNode catalog) {
        String templateId = plan.path("templateId").asText();
        JsonNode template = findTemplate(catalog, templateId);
        if (template == null) throw unavailable("策略目录暂不可用，无法锁定代码版本。");
        String strategyVersion = template.path("version").asText("1.0.0");
        String codeDigest = template.path("codeDigest").asText("");
        if (!codeDigest.matches("[0-9a-f]{64}")) {
            throw unavailable("策略目录缺少可核验的代码摘要。");
        }
        JsonNode rawEngine = catalog.path("engine");
        if (!rawEngine.isObject() || !rawEngine.path("name").isTextual()
                || !rawEngine.path("version").isTextual()
                || !rawEngine.path("ctaVersion").isTextual()
                || !rawEngine.path("ctaCommit").isTextual()) {
            throw unavailable("策略目录缺少执行引擎版本。");
        }
        String matchingRule = catalog.path("rules").path("matchingRule").asText(
                "next-bar-open-ohlc-no-intrabar-ordering-v1");
        ObjectNode lock = mapper.createObjectNode()
                .put("algorithmVersion", QuantOutOfSampleSupport.ALGORITHM_VERSION)
                .put("templateId", templateId).put("strategyVersion", strategyVersion)
                .put("strategyCodeDigest", codeDigest);
        ObjectNode engine = lock.putObject("engine");
        engine.put("name", rawEngine.path("name").asText())
                .put("version", rawEngine.path("version").asText())
                .put("ctaVersion", rawEngine.path("ctaVersion").asText())
                .put("ctaCommit", rawEngine.path("ctaCommit").asText());
        lock.put("matchingRule", matchingRule);
        ObjectNode contract = lock.putObject("contract")
                .put("instId", instrument.path("instId").asText())
                .put("ctType", instrument.path("ctType").asText())
                .put("settleCcy", instrument.path("settleCcy").asText())
                .put("ctValCcy", instrument.path("ctValCcy").asText())
                .put("state", instrument.path("state").asText())
                .put("ctVal", decimalText(instrument.path("ctVal")))
                .put("lotSz", decimalText(instrument.path("lotSz")))
                .put("minSz", decimalText(instrument.path("minSz")))
                .put("tickSz", decimalText(instrument.path("tickSz")));
        ObjectNode execution = lock.putObject("execution");
        execution.put("capital", plan.path("costs").path("capital").asText())
                .put("rate", plan.path("costs").path("rate").asText())
                .put("slippageBps", plan.path("costs").path("slippageBps").asText())
                .put("unitVolume", plan.path("costs").path("unitVolume").asText())
                .put("priceTick", decimalText(instrument.path("tickSz")))
                .put("includeFunding", false).put("seed", 0);
        return lock;
    }

    private static JsonNode findTemplate(JsonNode catalog, String templateId) {
        if (catalog == null || !catalog.path("templates").isArray()) return null;
        for (JsonNode item : catalog.path("templates")) {
            if (item.isObject() && templateId.equals(item.path("id").asText())) return item;
        }
        return null;
    }

    private static void validateInstrument(String instId, JsonNode spec) {
        if (spec == null || !spec.isObject() || !instId.equals(spec.path("instId").asText())
                || !"linear".equals(spec.path("ctType").asText())
                || !"USDT".equals(spec.path("settleCcy").asText())
                || !instId.substring(0, instId.indexOf('-')).equals(spec.path("ctValCcy").asText())) {
            throw upstream("公开合约规格与所选 USDT 线性永续合约不匹配。");
        }
        if (!"live".equals(spec.path("state").asText())) throw bad("所选 OKX 合约当前不可交易。");
        for (String key : List.of("ctVal", "tickSz", "lotSz", "minSz")) {
            JsonNode value = spec.path(key);
            if (!value.isNumber() || !Double.isFinite(value.doubleValue())
                    || value.decimalValue().compareTo(new BigDecimal("0.00000001")) < 0) {
                throw upstream("公开合约规格缺少有效面值、精度或最小张数。");
            }
        }
    }

    private String json(JsonNode value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception exception) {
            throw new IllegalStateException("无法保存样本外 JSON。", exception);
        }
    }

    private JsonNode read(String value) {
        try {
            return mapper.readTree(value);
        } catch (Exception exception) {
            throw new IllegalStateException("数据库中的样本外 JSON 已损坏。", exception);
        }
    }

    private static String decimalText(JsonNode node) {
        if (node == null || !node.isNumber()) throw bad("成本与数量假设必须是数值。");
        return QuantOutOfSampleSupport.decimal(node.decimalValue());
    }

    private static String text(JsonNode input, String key, int min, int max) {
        JsonNode node = input.get(key);
        if (node == null || !node.isTextual() || node.asText().isBlank()
                || node.asText().length() < min || node.asText().length() > max) {
            throw bad(key + " 必须为 " + min + " 至 " + max + " 个字符的有效文本。");
        }
        return node.asText();
    }

    private static String textValue(JsonNode input, String key, int min, int max) {
        JsonNode node = input.get(key);
        if (node == null || !node.isTextual() || node.asText().length() < min || node.asText().length() > max) {
            throw upstream("量化服务结果缺少有效 " + key + "。");
        }
        return node.asText();
    }

    private static String digestText(JsonNode input, String key) {
        String value = textValue(input, key, 64, 64);
        if (!value.matches("[0-9a-f]{64}")) throw upstream("量化服务结果中的 " + key + " 无效。");
        return value;
    }

    private static int integer(JsonNode input, String key, int min, int max) {
        JsonNode node = input.get(key);
        if (node == null || !node.isIntegralNumber() || !node.canConvertToInt()
                || node.intValue() < min || node.intValue() > max) {
            throw bad(key + " 必须为 " + min + " 至 " + max + " 的整数。");
        }
        return node.intValue();
    }

    private static long integral(JsonNode input, String key, long min, long max) {
        JsonNode node = input.get(key);
        if (node == null || !node.isIntegralNumber() || !node.canConvertToLong()
                || node.longValue() < min || node.longValue() > max) {
            throw bad(key + " 必须为 " + min + " 至 " + max + " 的整数。");
        }
        return node.longValue();
    }

    private static boolean missingData(RuntimeException failure) {
        String reason = safeReason(failure);
        return failure instanceof MissingDataException || reason.contains("历史")
                || reason.contains("K 线") || reason.contains("行情") || reason.contains("不足")
                || reason.contains("缺口") || reason.contains("尚未同步") || reason.contains("等待新样本")
                || reason.contains("数据");
    }

    private static boolean needsPlanRebuild(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            String message = current.getMessage();
            if (current instanceof ResponseStatusException status && status.getReason() != null) {
                message = status.getReason();
            }
            if (message != null && (message.contains("需要重建方案")
                    || message.contains("NEEDS_PLAN_REBUILD"))) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static String safeReason(Throwable failure) {
        String message = failure.getMessage();
        if (failure instanceof ResponseStatusException status && status.getReason() != null) {
            message = status.getReason();
        }
        if (message == null || message.isBlank()) message = failure.getClass().getSimpleName();
        return message.length() <= 1000 ? message : message.substring(0, 1000);
    }

    private static ResponseStatusException bad(String detail) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail);
    }

    private static ResponseStatusException conflict(String detail) {
        return new ResponseStatusException(HttpStatus.CONFLICT, detail);
    }

    private static ResponseStatusException notFound(String detail) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, detail);
    }

    private static ResponseStatusException unavailable(String detail) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, detail);
    }

    private static ResponseStatusException upstream(String detail) {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, detail);
    }

    private static MissingDataException dataMissing(String detail) {
        return new MissingDataException(detail);
    }

    private record Candidates(ArrayNode node, ArrayNode digests, String digest) { }

    private static final class MissingDataException extends RuntimeException {
        MissingDataException(String message) { super(message); }
    }
}
