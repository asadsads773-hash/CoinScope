package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.auth.AuthPrincipal;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Validation-only strategy competition. Tasks, input digests, versions, results
 * and failure reasons live in the same research job registry as item 23; the
 * Python replay only produces research evidence and can never start a strategy.
 */
@Service
public class QuantStrategyCompetitionService {
    static final String TASK_TYPE = "STRATEGY_COMPETITION";
    static final String ALGORITHM_VERSION = "v12-strategy-competition-2";
    private static final Set<String> FIELDS = Set.of(
            "instId", "bar", "bars", "capital", "rate", "slippageBps", "unitVolume",
            "includeFunding", "cases", "baselineId", "breakoutWindow", "risk",
            "registration", "references");
    private static final Set<String> REFERENCE_TYPES = Set.of(
            "BACKTEST", "FACTOR_MINING", "FUSION_EXPERIMENT", "OUT_OF_SAMPLE");

    private final QuantResearchJobRepository repository;
    private final QuantStrategyCompetitionProperties properties;
    private final QuantTradingService history;
    private final OKXDemoGateway market;
    private final QuantServiceClient runtime;
    private final ObjectMapper mapper;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Semaphore comparison = new Semaphore(1);
    private final String workerId = "competition-worker-" + UUID.randomUUID();

    public QuantStrategyCompetitionService(
            QuantResearchJobRepository repository,
            QuantStrategyCompetitionProperties properties,
            QuantTradingService history,
            OKXDemoGateway market,
            QuantServiceClient runtime,
            ObjectMapper mapper,
            JdbcTemplate jdbc,
            Clock clock) {
        this.repository = repository;
        this.properties = properties;
        this.history = history;
        this.market = market;
        this.runtime = runtime;
        this.mapper = mapper;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public JsonNode submit(AuthPrincipal actor, String headerKey, JsonNode body) {
        requireEnabled();
        if (body == null || !body.isObject()) {
            throw bad("策略竞争请求必须是 JSON 对象。");
        }
        ObjectNode input = ((ObjectNode) body).deepCopy();
        String bodyKey = input.path("idempotencyKey").isTextual() ? input.path("idempotencyKey").asText() : null;
        input.remove("idempotencyKey");
        String key = headerKey != null && !headerKey.isBlank() ? headerKey.trim() : bodyKey;
        if (key == null || key.isBlank() || key.length() > 128 || key.chars().anyMatch(character -> character < 32)) {
            throw bad("策略竞争任务需要 1 至 128 字符的幂等键。");
        }
        input.fieldNames().forEachRemaining(field -> {
            if (!FIELDS.contains(field)) throw bad("不支持的策略竞争字段：" + field);
        });
        if (!input.path("includeFunding").isBoolean()) {
            throw bad("请选择资金费口径。");
        }
        if (!input.path("baselineId").isTextual() || input.path("baselineId").asText().isBlank()) {
            throw bad("策略竞争需要指定基准候选。");
        }
        String submissionDigest = QuantResearchDigest.sha256(QuantResearchDigest.canonical(input));
        var existing = repository.findIdempotent(actor.accountId(), TASK_TYPE, key);
        if (existing.isPresent()) return replay(actor, existing.get(), submissionDigest);

        try {
            comparison.acquire();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "策略竞争等待执行时被中断，请按幂等键重试。", exception);
        }
        QuantResearchJobRepository.JobRow claimed = null;
        try {
            existing = repository.findIdempotent(actor.accountId(), TASK_TYPE, key);
            if (existing.isPresent()) return replay(actor, existing.get(), submissionDigest);
            Prepared prepared = prepare(actor, input);
            String requestDigest = QuantResearchDigest.sha256(
                    QuantResearchDigest.canonical(prepared.payload()));
            ObjectNode digestView = prepared.payload().deepCopy();
            digestView.put("algorithmVersion", ALGORITHM_VERSION);
            String inputDigest = QuantResearchDigest.sha256(QuantResearchDigest.canonical(digestView));
            long now = clock.millis();
            String jobId = UUID.randomUUID().toString();
            prepared.payload().put("taskId", jobId);
            QuantResearchJobRepository.NewJob newJob = new QuantResearchJobRepository.NewJob(
                    jobId, TASK_TYPE, actor.username(), actor.accountId(), key,
                    submissionDigest, requestDigest, inputDigest, prepared.baselineId(),
                    prepared.strategyVersion(), ALGORITHM_VERSION, prepared.capital(),
                    write(prepared.payload()), now);
            QuantResearchJobRepository.JobRow inserted;
            try {
                inserted = repository.insert(newJob);
            } catch (DuplicateKeyException exception) {
                QuantResearchJobRepository.JobRow raced = repository.findIdempotent(
                                actor.accountId(), TASK_TYPE, key)
                        .orElseThrow(() -> exception);
                return replay(actor, raced, submissionDigest);
            }
            claimed = repository.claimOwned(inserted.id(), actor.accountId(), workerId,
                    clock.millis(), properties.getLeaseMs()).orElse(null);
            if (claimed == null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "策略竞争任务领取失败，请重新打开任务核对。");
            }
            JsonNode raw = runtime.competition(prepared.payload());
            verifyResult(raw, prepared.payload());
            if (!repository.complete(claimed.id(), workerId, write(raw), clock.millis())) {
                return detail(actor, claimed.id());
            }
            return detail(actor, claimed.id());
        } catch (DuplicateKeyException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "同一幂等键已用于不同的策略竞争输入。");
        } catch (RuntimeException exception) {
            if (claimed != null) {
                repository.fail(claimed.id(), workerId, failure(exception), clock.millis());
                return detail(actor, claimed.id());
            }
            throw exception;
        } finally {
            comparison.release();
        }
    }

    public JsonNode list(AuthPrincipal actor, String status, int limit) {
        if (limit < 1 || limit > 100) throw bad("limit 必须在 1 至 100 之间。");
        String normalizedStatus = status == null || status.isBlank() ? null : status.trim().toUpperCase();
        ObjectNode result = mapper.createObjectNode().put("taskType", TASK_TYPE);
        ArrayNode jobs = result.putArray("jobs");
        for (var row : repository.list(actor.accountId(), TASK_TYPE, normalizedStatus, limit)) {
            jobs.add(snapshot(row, false, false));
        }
        return result;
    }

    public JsonNode detail(AuthPrincipal actor, String jobId) {
        return snapshot(owned(actor, jobId), true, true);
    }

    public JsonNode resume(AuthPrincipal actor, String jobId) {
        requireEnabled();
        QuantResearchJobRepository.JobRow existing = owned(actor, jobId);
        if (!"QUEUED".equals(existing.status()) && !"RUNNING".equals(existing.status())) {
            return detail(actor, jobId);
        }
        if (!comparison.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "已有策略竞争任务正在运行，请稍后重试。");
        }
        QuantResearchJobRepository.JobRow claimed = null;
        try {
            claimed = repository.claimOwned(jobId, actor.accountId(), workerId,
                    clock.millis(), properties.getLeaseMs()).orElse(null);
            if (claimed == null || !jobId.equals(claimed.id())) return detail(actor, jobId);
            if ("RUNNING".equals(existing.status())) {
                repository.markRecovered(jobId, workerId, "按冻结输入恢复未完成任务",
                        clock.millis());
            }
            JsonNode frozen = readJson(claimed.inputJson());
            JsonNode raw = runtime.competition(frozen);
            verifyResult(raw, frozen);
            repository.complete(claimed.id(), workerId, write(raw), clock.millis());
            return detail(actor, jobId);
        } catch (RuntimeException exception) {
            if (claimed != null) {
                repository.fail(claimed.id(), workerId, failure(exception), clock.millis());
            }
            return detail(actor, jobId);
        } finally {
            comparison.release();
        }
    }

    public JsonNode types() {
        return typeSnapshot();
    }

    public JsonNode setTypeEnabled(AuthPrincipal actor, boolean enabled) {
        repository.saveTypeSetting(TASK_TYPE, enabled, actor.username(), clock.millis());
        return typeSnapshot();
    }

    boolean taskTypeEnabled() {
        return repository.findTypeSetting(TASK_TYPE)
                .map(QuantResearchJobRepository.TypeSetting::enabled)
                .orElse(false);
    }

    private void requireEnabled() {
        if (!properties.isEnabled() || !taskTypeEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    !properties.isEnabled() ? "策略竞争功能未启用。" : "策略竞争任务类型已停用。");
        }
    }

    private Prepared prepare(AuthPrincipal actor, ObjectNode input) {
        JsonNode casesNode = input.get("cases");
        if (!casesNode.isArray() || casesNode.size() < 2 || casesNode.size() > 15) {
            throw bad("策略竞争需要 2 至 15 个候选。");
        }
        ObjectNode common = mapper.createObjectNode();
        for (String field : List.of("instId", "bar", "bars", "capital", "rate", "slippageBps", "unitVolume")) {
            if (input.has(field)) common.set(field, input.get(field));
        }
        if (!common.has("capital")) common.put("capital", 10000);
        Set<String> ids = new HashSet<>();
        java.util.Map<String, ObjectNode> candidateViews = new java.util.LinkedHashMap<>();
        QuantRobustnessRequest first = null;
        int warmup = 0;
        for (JsonNode item : casesNode) {
            if (!item.isObject() || !item.path("templateId").isTextual()
                    || !item.path("parameters").isObject()) {
                throw bad("竞争候选需要提供模板和对应参数。");
            }
            item.fieldNames().forEachRemaining(field -> {
                if (!Set.of("candidateId", "templateId", "parameters", "strategyVersion", "derivedKind")
                        .contains(field)) throw bad("竞争候选包含未知字段：" + field);
            });
            String candidateId = item.has("candidateId")
                    ? item.path("candidateId").asText() : item.path("templateId").asText();
            if (candidateId.isBlank() || candidateId.length() > 128) {
                throw bad("竞争候选唯一 ID 无效。");
            }
            String derivedKind = item.path("derivedKind").isTextual()
                    ? item.path("derivedKind").asText() : null;
            if (derivedKind != null && (!"breakout-filter".equals(derivedKind)
                    || !"double-ma".equals(item.path("templateId").asText()))) {
                throw bad("派生候选类型或模板无效。");
            }
            ObjectNode request = common.deepCopy().put("templateId", item.path("templateId").textValue());
            if (item.has("parameters")) request.set("parameters", item.get("parameters"));
            QuantRobustnessRequest parsed = QuantRobustnessRequest.parse(
                    request, mapper, new BigDecimal("100"));
            QuantBacktestRequest settings = parsed.history();
            QuantStrategyAvailability.requireSelectable(settings);
            if (!ids.add(candidateId)) throw bad("竞争候选唯一 ID 不得重复。");
            if (first == null) first = parsed;
            warmup = Math.max(warmup, QuantBacktestRequest.warmupBars(settings.templateId(), settings.bar()));
            ObjectNode candidate = mapper.createObjectNode()
                    .put("candidateId", candidateId).put("templateId", settings.templateId());
            candidate.set("parameters", settings.payload().get("parameters"));
            if (derivedKind != null) candidate.put("derivedKind", derivedKind);
            if (item.has("strategyVersion")) {
                if (!item.path("strategyVersion").isTextual()
                        || item.path("strategyVersion").asText().isBlank()) {
                    throw bad("竞争候选策略版本无效。");
                }
                candidate.put("strategyVersion", item.path("strategyVersion").asText());
            }
            candidateViews.put(candidateId, candidate);
        }
        String baselineId = input.path("baselineId").asText();
        if (!ids.contains(baselineId)) throw bad("基准候选必须属于本次参与比较的候选。");
        JsonNode registration = input.get("registration");
        QuantBacktestRequest settings = first.history();
        ObjectNode trustedRegistration = null;
        ArrayNode selectedCases = mapper.createArrayNode();
        if (registration == null || registration.isNull()) {
            for (ObjectNode candidate : candidateViews.values()) {
                if (!candidate.has("strategyVersion")) {
                    candidate.put("strategyVersion", derivedCandidateVersion(candidate, settings,
                            first.unitVolume(), first.slippageBps(), input.path("includeFunding").booleanValue()));
                }
                selectedCases.add(candidate);
            }
        } else {
            if (!registration.isObject()
                    || registration.size() != 4
                    || !registration.path("validationWindow").isObject()
                    || !registration.path("holdoutWindow").isObject()
                    || !registration.path("candidates").isArray()
                    || !registration.path("evidence").isArray()
                    || registration.path("evidence").size() != 1) {
                throw bad("登记必须完整包含验证期、保留期、候选版本与证据。");
            }
            validateWindow(registration.path("validationWindow"), "验证期");
            validateWindow(registration.path("holdoutWindow"), "保留期");
            if (overlaps(registration.path("validationWindow"), registration.path("holdoutWindow"))) {
                throw bad("登记验证期与保留期不得重叠。");
            }
            ArrayNode registeredCases = (ArrayNode) registration.path("candidates");
            if (registeredCases.size() != ids.size()) {
                throw bad("登记候选集合与冻结请求不一致。");
            }
            Set<String> registeredIds = new HashSet<>();
            for (JsonNode item : registeredCases) {
                if (!item.isObject() || !item.path("candidateId").isTextual()
                        || !item.path("templateId").isTextual() || !item.path("parameters").isObject()
                        || !item.path("strategyVersion").isTextual()
                        || item.path("candidateId").asText().isBlank()
                        || item.path("strategyVersion").asText().isBlank()) {
                    throw bad("登记候选需要编号、模板、参数与策略版本。");
                }
                String id = item.path("candidateId").asText();
                if (!registeredIds.add(id) || !candidateViews.containsKey(id)) {
                    throw bad("登记候选重复或不属于冻结请求。");
                }
                ObjectNode frozenCase = candidateViews.get(id);
                if (!frozenCase.path("templateId").asText().equals(item.path("templateId").asText())
                        || !sameJson(frozenCase.path("parameters"), item.path("parameters"))
                        || (frozenCase.has("strategyVersion")
                        && !frozenCase.path("strategyVersion").asText()
                        .equals(item.path("strategyVersion").asText()))) {
                    throw bad("登记候选身份、参数或版本与冻结请求不一致。");
                }
                if (frozenCase.has("derivedKind")) {
                    if (item.has("derivedKind") && !frozenCase.path("derivedKind").asText()
                            .equals(item.path("derivedKind").asText())) {
                        throw bad("登记派生候选类型与冻结请求不一致。");
                    }
                    ((ObjectNode) item).put("derivedKind", frozenCase.path("derivedKind").asText());
                } else if (item.has("derivedKind") && !item.path("derivedKind").isNull()) {
                    throw bad("普通候选不得登记为派生候选。");
                }
                frozenCase.put("strategyVersion", item.path("strategyVersion").asText());
            }
            if (!registeredIds.equals(ids)) throw bad("登记候选集合与冻结请求不一致。");
            JsonNode evidence = registration.path("evidence").get(0);
            ObjectNode trustedEvidence = resolveEvidence(actor, evidence,
                    registration.path("validationWindow"), registration.path("holdoutWindow"),
                    registeredCases);
            trustedRegistration = mapper.createObjectNode();
            trustedRegistration.set("validationWindow", registration.path("validationWindow").deepCopy());
            trustedRegistration.set("holdoutWindow", registration.path("holdoutWindow").deepCopy());
            ArrayNode normalizedRegistered = trustedRegistration.putArray("candidates");
            for (JsonNode item : registeredCases) normalizedRegistered.add(item.deepCopy());
            trustedRegistration.putArray("evidence").add(trustedEvidence);
            for (ObjectNode candidate : candidateViews.values()) selectedCases.add(candidate);
        }
        JsonNode breakout = input.get("breakoutWindow");
        long derivedCount = selectedCases.findValues("derivedKind").stream()
                .filter(node -> "breakout-filter".equals(node.asText())).count();
        if (breakout == null && derivedCount > 0) {
            throw bad("已登记派生候选缺少对应派生参数。");
        }
        if (breakout != null && (!breakout.isIntegralNumber() || !breakout.canConvertToInt()
                || breakout.intValue() < 2 || breakout.intValue() > 99 || derivedCount != 1)) {
            throw bad("额外派生候选必须先在请求中登记，突破周期应为 2 至 99 根。");
        }
        boolean includeFunding = input.path("includeFunding").booleanValue();
        if (includeFunding && (settings.bars() - warmup) * settings.intervalMillis() > Duration.ofDays(88).toMillis()) {
            throw bad("含历史资金费的交易区间最多 88 天，请减少 K 线数量。");
        }
        JsonNode instrument = market.instrument(settings.instId());
        validateInstrument(settings.instId(), instrument, first.unitVolume());
        ObjectNode payload = history.prepareRobustnessHistory(settings);
        payload.put("unitVolume", first.unitVolume()).put("slippageBps", first.slippageBps())
                .put("includeFunding", includeFunding).put("baselineId", baselineId);
        payload.set("instrument", instrument);
        payload.set("cases", selectedCases);
        if (trustedRegistration != null) payload.set("registration", trustedRegistration);
        if (breakout != null) payload.set("breakoutWindow", breakout);
        for (String optional : List.of("risk", "selectionWindow", "holdoutWindow")) {
            if (input.has(optional)) throw bad("验证窗口只能通过 registration 提交。");
        }
        ArrayNode references = resolveReferences(actor, input.get("references"));
        if (references.size() > 0) payload.set("references", references);
        if (includeFunding) {
            JsonNode candles = payload.get("candles");
            long start = Instant.parse(candles.get(warmup).path("datetime").asText()).toEpochMilli();
            long end = Instant.parse(candles.get(candles.size() - 1).path("datetime").asText()).toEpochMilli()
                    + settings.intervalMillis();
            payload.set("funding", market.fundingHistory(settings.instId(), start, end));
        }
        ObjectNode versionBasis = mapper.createObjectNode()
                .put("instId", settings.instId()).put("bar", settings.bar())
                .put("baselineId", baselineId).put("algorithmVersion", ALGORITHM_VERSION);
        versionBasis.set("cases", selectedCases.deepCopy());
        for (String optional : List.of("breakoutWindow", "risk", "registration", "references")) {
            if (payload.has(optional)) versionBasis.set(optional, payload.get(optional).deepCopy());
        }
        versionBasis.put("capital", settings.payload().path("capital").decimalValue().stripTrailingZeros().toPlainString())
                .put("rate", settings.payload().path("rate").decimalValue().stripTrailingZeros().toPlainString())
                .put("slippageBps", first.slippageBps().stripTrailingZeros().toPlainString())
                .put("unitVolume", first.unitVolume().stripTrailingZeros().toPlainString());
        String strategyVersion = "competition-" + QuantResearchDigest.sha256(
                QuantResearchDigest.canonical(versionBasis)).substring(0, 16);
        BigDecimal capital = settings.payload().path("capital").decimalValue();
        return new Prepared(payload, baselineId, strategyVersion, capital);
    }

    private void verifyResult(JsonNode raw, JsonNode frozen) {
        boolean registeredMode = frozen.path("registration").isObject();
        if (raw == null || !raw.isObject() || !TASK_TYPE.equals(raw.path("taskType").asText())
                || !"research".equals(raw.path("executionMode").asText())
                || !ALGORITHM_VERSION.equals(raw.path("algorithmVersion").asText())
                || !raw.path("inputDigest").isTextual() || raw.path("inputDigest").asText().length() != 64
                || raw.path("strategyStarted").asBoolean(true)
                || raw.path("ordersSubmitted").asLong(1) != 0
                || raw.path("paperFillsConfirmedByExchange").asBoolean(true)
                || !raw.path("capital").path("merged").isBoolean()
                || raw.path("capital").path("merged").booleanValue()
                || raw.path("selection").path("holdoutUsedForComparison").asBoolean(true)
                || raw.path("selection").path("independentValidationChampion")
                .asBoolean(!registeredMode) != registeredMode
                || !raw.path("budget").path("limited").asBoolean()
                || raw.path("budget").path("deployedCapitalUsdt").asDouble(1) != 0
                || raw.path("budget").path("ordersSubmitted").asLong(1) != 0
                || !raw.path("noQualifiedStrategy").isBoolean()
                || !raw.path("allEliminated").isBoolean()
                || !(raw.path("champion").isNull()
                || raw.path("champion").isTextual())
                || !raw.path("selection").path("window").asText().equals(
                        registeredMode ? "REGISTERED_VALIDATION" : "ORDINARY_REPLAY_COMPARISON")
                || !raw.path("registrationStatus").asText().equals(
                        registeredMode ? "VERIFIED" : "ABSENT")
                || (!registeredMode && raw.path("champion").isTextual())
                || !frozen.path("baselineId").asText().equals(raw.path("baselineId").asText())) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "量化服务返回了无效或越权的策略竞争结果。");
        }
        JsonNode candidates = raw.path("candidates");
        JsonNode frozenCases = frozen.path("cases");
        if (!candidates.isArray() || !frozenCases.isArray()
                || candidates.size() < 2 || candidates.size() != frozenCases.size()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "量化服务返回了无效候选集合。");
        }
        java.util.Map<String, JsonNode> expected = new java.util.LinkedHashMap<>();
        for (JsonNode item : frozenCases) {
            JsonNode previous = expected.put(item.path("candidateId").asText(), item);
            if (previous != null) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "冻结候选唯一 ID 重复。");
            }
        }
        Set<String> observed = new HashSet<>();
        boolean qualified = false;
        String qualifiedFirst = null;
        for (JsonNode candidate : candidates) {
            String id = candidate.path("candidateId").asText();
            JsonNode frozenCase = expected.get(id);
            if (id.isBlank() || frozenCase == null || !observed.add(id)
                    || !candidate.path("registered").asBoolean(false)
                    || !frozenCase.path("templateId").asText().equals(candidate.path("templateId").asText())
                    || !sameJson(frozenCase.path("parameters"), candidate.path("parameters"))
                    || !frozenCase.path("strategyVersion").asText()
                    .equals(candidate.path("candidateVersion").asText())
                    || !frozenCase.path("strategyVersion").asText()
                    .equals(candidate.path("strategyVersion").asText())) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "量化服务返回了未登记或重复候选。");
            }
            if ("QUALIFIED".equals(candidate.path("status").asText())) {
                qualified = true;
                if (qualifiedFirst == null) qualifiedFirst = id;
            }
        }
        if (!observed.equals(expected.keySet())) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "量化服务候选集合与冻结登记不一致。");
        }
        boolean passed = candidates.findValues("status").stream()
                .anyMatch(status -> Set.of("QUALIFIED", "REPLAY_RANKED").contains(status.asText()));
        if (raw.path("allEliminated").booleanValue() != !passed) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "全部淘汰状态与候选结果不一致。");
        }
        if (raw.path("noQualifiedStrategy").booleanValue() != !qualified) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "无合格策略状态与候选结果不一致。");
        }
        String champion = raw.path("champion").isTextual() ? raw.path("champion").asText() : null;
        if (registeredMode) {
            if ((qualifiedFirst == null && champion != null)
                    || (qualifiedFirst != null && !qualifiedFirst.equals(champion))) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "量化服务返回的冠军与合格候选不一致。");
            }
        }
        if (champion == null) {
            if (!raw.path("candidateRecord").isNull()) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "无冠军时不得形成候选记录。");
            }
        } else if (!"CANDIDATE_ONLY".equals(raw.path("candidateRecord").path("state").asText())
                || raw.path("candidateRecord").path("promotion").asBoolean(true)
                || raw.path("candidateRecord").path("executionStarted").asBoolean(true)) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "量化服务返回了无效候选记录。");
        }
        JsonNode rawRegistration = raw.path("registration");
        JsonNode frozenRegistration = frozen.path("registration");
        if ((registeredMode && (!sameWindow(rawRegistration.path("validationWindow"),
                frozenRegistration.path("validationWindow"))
                || !sameWindow(rawRegistration.path("holdoutWindow"),
                frozenRegistration.path("holdoutWindow"))
                || !sameEvidence(rawRegistration.path("evidence"),
                frozenRegistration.path("evidence"))))
                || (!registeredMode && !rawRegistration.isNull())) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "量化服务登记信息与冻结请求不一致。");
        }
    }

    private String derivedCandidateVersion(ObjectNode candidate, QuantBacktestRequest settings,
                                            BigDecimal unitVolume, BigDecimal slippageBps,
                                            boolean includeFunding) {
        ObjectNode basis = mapper.createObjectNode();
        basis.set("candidateId", candidate.path("candidateId"));
        basis.set("templateId", candidate.path("templateId"));
        basis.set("parameters", candidate.path("parameters"));
        basis.put("instId", settings.instId()).put("bar", settings.bar())
                .put("capital", settings.payload().path("capital").decimalValue().stripTrailingZeros().toPlainString())
                .put("rate", settings.payload().path("rate").decimalValue().stripTrailingZeros().toPlainString())
                .put("slippageBps", slippageBps.stripTrailingZeros().toPlainString())
                .put("unitVolume", unitVolume.stripTrailingZeros().toPlainString())
                .put("includeFunding", includeFunding);
        if (candidate.has("derivedKind")) basis.put("derivedKind", candidate.path("derivedKind").asText());
        return "cand-" + QuantResearchDigest.sha256(QuantResearchDigest.canonical(basis)).substring(0, 16);
    }

    private ObjectNode resolveEvidence(AuthPrincipal actor, JsonNode evidence,
                                       JsonNode validationWindow, JsonNode holdoutWindow,
                                       JsonNode registeredCases) {
        if (!evidence.isObject() || !"OUT_OF_SAMPLE".equals(evidence.path("taskType").asText())
                || !evidence.path("taskId").isTextual() || evidence.path("taskId").asText().isBlank()
                || !evidence.path("versionNumber").isIntegralNumber()
                || !evidence.path("candidateId").isTextual()
                || !evidence.path("strategyVersion").isTextual()
                || !digest(evidence.path("inputDigest").asText())
                || !digest(evidence.path("resultDigest").asText())
                || evidence.path("verified").asBoolean(false) != true) {
            throw bad("验证冠军证据必须绑定已登记的样本外任务版本、窗口及输入/结果摘要。");
        }
        validateWindow(evidence.path("window"), "证据窗口");
        if (!evidence.path("window").equals(validationWindow)
                || overlaps(evidence.path("window"), holdoutWindow)) {
            throw bad("证据窗口必须等于登记验证期且不得触碰保留期。");
        }
        int versionNumber = evidence.path("versionNumber").asInt();
        List<EvidenceRow> rows = jdbc.query("""
                SELECT t.owner_account_id, t.status, v.status, v.input_digest, v.version_key, v.result_digest,
                       t.plan_json
                FROM quant_oos_task t JOIN quant_oos_version v ON v.task_id=t.task_id
                WHERE t.task_id=? AND v.version_number=?
                """, (rs, index) -> new EvidenceRow(rs.getString(1), rs.getString(2),
                rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6),
                rs.getString(7)),
                evidence.path("taskId").asText(), versionNumber);
        EvidenceRow row = rows.stream().findFirst()
                .orElseThrow(() -> unavailable("引用的验证版本不存在。"));
        if (!actor.accountId().equals(row.owner())
                || !"COMPLETED".equals(row.taskStatus())
                || !"READY_FOR_HOLDOUT".equals(row.versionStatus())
                || !digest(row.inputDigest()) || !digest(row.resultDigest())) {
            throw unavailable("验证版本未成功、已触碰保留期、缺少摘要或不属于当前账户。");
        }
        if (!row.inputDigest().equals(evidence.path("inputDigest").asText())
                || !row.resultDigest().equals(evidence.path("resultDigest").asText())) {
            throw unavailable("验证证据摘要与登记版本不一致。");
        }
        String versionKey = row.versionKey();
        if (versionKey == null || versionKey.isBlank()) {
            versionKey = evidence.path("taskId").asText() + "@v" + versionNumber;
        }
        if (!versionKey.equals(evidence.path("strategyVersion").asText())) {
            throw unavailable("验证证据策略版本与登记版本不一致。");
        }
        boolean linked = false;
        for (JsonNode candidate : registeredCases) {
            if (evidence.path("candidateId").asText().equals(candidate.path("candidateId").asText())
                    && versionKey.equals(candidate.path("strategyVersion").asText())) {
                linked = true;
                break;
            }
        }
        if (!linked) {
            throw unavailable("验证证据必须绑定登记候选的具体策略版本。");
        }
        JsonNode plan;
        try {
            plan = mapper.readTree(row.planJson());
        } catch (Exception exception) {
            throw unavailable("验证版本缺少可核验的计划窗口。");
        }
        if (!plan.path("holdoutStartMs").canConvertToLong()
                || !plan.path("holdoutEndMs").canConvertToLong()
                || !plan.path("trainStartMs").canConvertToLong()
                || !plan.path("developmentEndMs").canConvertToLong()) {
            throw unavailable("验证版本计划缺少开发期或保留期窗口。");
        }
        Instant holdoutFrom = Instant.ofEpochMilli(plan.path("holdoutStartMs").asLong());
        Instant holdoutTo = Instant.ofEpochMilli(plan.path("holdoutEndMs").asLong());
        if (!Instant.parse(holdoutWindow.path("from").asText()).equals(holdoutFrom)
                || !Instant.parse(holdoutWindow.path("to").asText()).equals(holdoutTo)) {
            throw unavailable("登记保留期与验证任务计划不一致。");
        }
        Instant trainFrom = Instant.ofEpochMilli(plan.path("trainStartMs").asLong());
        Instant devTo = Instant.ofEpochMilli(plan.path("developmentEndMs").asLong());
        if (Instant.parse(validationWindow.path("from").asText()).isBefore(trainFrom)
                || Instant.parse(validationWindow.path("to").asText()).isAfter(devTo)) {
            throw unavailable("登记验证期超出验证任务的非保留开发窗口。");
        }
        ObjectNode trusted = mapper.createObjectNode().put("taskType", "OUT_OF_SAMPLE")
                .put("taskId", evidence.path("taskId").asText())
                .put("versionNumber", versionNumber)
                .put("candidateId", evidence.path("candidateId").asText())
                .put("strategyVersion", versionKey)
                .put("inputDigest", row.inputDigest()).put("resultDigest", row.resultDigest())
                .put("verified", true);
        trusted.set("window", evidence.path("window").deepCopy());
        return trusted;
    }

    private static void validateWindow(JsonNode window, String label) {
        if (!window.isObject() || !window.path("from").isTextual() || !window.path("to").isTextual()) {
            throw bad(label + "必须包含 from 与 to。");
        }
        try {
            if (!Instant.parse(window.path("from").asText()).isBefore(
                    Instant.parse(window.path("to").asText()))) throw bad(label + "范围无效。");
        } catch (RuntimeException exception) {
            throw bad(label + "不是有效的 ISO 时间。");
        }
    }

    private static boolean overlaps(JsonNode left, JsonNode right) {
        Instant leftStart = Instant.parse(left.path("from").asText());
        Instant leftEnd = Instant.parse(left.path("to").asText());
        Instant rightStart = Instant.parse(right.path("from").asText());
        Instant rightEnd = Instant.parse(right.path("to").asText());
        return leftStart.isBefore(rightEnd) && rightStart.isBefore(leftEnd);
    }

    private static boolean within(JsonNode inner, JsonNode outer) {
        return !Instant.parse(inner.path("from").asText()).isBefore(
                Instant.parse(outer.path("from").asText()))
                && !Instant.parse(inner.path("to").asText()).isAfter(
                Instant.parse(outer.path("to").asText()));
    }

    private static boolean sameJson(JsonNode left, JsonNode right) {
        if (left == null || right == null) return left == right;
        if (left.isNumber() && right.isNumber()) {
            return left.decimalValue().compareTo(right.decimalValue()) == 0;
        }
        if (left.isObject() && right.isObject()) {
            if (left.size() != right.size()) return false;
            var fields = left.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                if (!right.has(field.getKey())
                        || !sameJson(field.getValue(), right.get(field.getKey()))) return false;
            }
            return true;
        }
        if (left.isArray() && right.isArray()) {
            if (left.size() != right.size()) return false;
            for (int index = 0; index < left.size(); index++) {
                if (!sameJson(left.get(index), right.get(index))) return false;
            }
            return true;
        }
        return left.equals(right);
    }

    private static boolean sameWindow(JsonNode left, JsonNode right) {
        try {
            return Instant.parse(left.path("from").asText())
                    .equals(Instant.parse(right.path("from").asText()))
                    && Instant.parse(left.path("to").asText())
                    .equals(Instant.parse(right.path("to").asText()));
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private static boolean sameEvidence(JsonNode left, JsonNode right) {
        if (!left.isArray() || !right.isArray() || left.size() != 1 || right.size() != 1) {
            return false;
        }
        JsonNode first = left.get(0);
        JsonNode second = right.get(0);
        return first.isObject() && second.isObject()
                && first.path("taskType").asText().equals(second.path("taskType").asText())
                && first.path("taskId").asText().equals(second.path("taskId").asText())
                && first.path("versionNumber").asInt(-1) == second.path("versionNumber").asInt(-2)
                && first.path("candidateId").asText().equals(second.path("candidateId").asText())
                && first.path("strategyVersion").asText().equals(second.path("strategyVersion").asText())
                && first.path("inputDigest").asText().equals(second.path("inputDigest").asText())
                && first.path("resultDigest").asText().equals(second.path("resultDigest").asText())
                && first.path("verified").asBoolean(false)
                && second.path("verified").asBoolean(false)
                && sameWindow(first.path("window"), second.path("window"));
    }

    private ArrayNode resolveReferences(AuthPrincipal actor, JsonNode requested) {
        List<ObjectNode> resolved = new ArrayList<>();
        if (requested != null && !requested.isNull()) {
            if (!requested.isArray() || requested.size() > 64) {
                throw bad("引用结果必须为至多 64 项的数组。");
            }
            Set<String> seen = new HashSet<>();
            for (JsonNode item : requested) {
                if (item == null || !item.isObject() || !item.path("taskType").isTextual()
                        || !item.path("taskId").isTextual()) {
                    throw bad("引用结果需要提供任务类型和任务编号。");
                }
                String type = item.path("taskType").asText();
                String id = item.path("taskId").asText();
                if (!REFERENCE_TYPES.contains(type) || id.isBlank() || id.length() > 64
                        || !seen.add(type + ":" + id)) {
                    throw bad("引用任务类型无效、重复或编号超限。");
                }
                resolved.add(switch (type) {
                    case "BACKTEST", "FUSION_EXPERIMENT" -> researchJobReference(actor, type, id);
                    case "FACTOR_MINING" -> factorTaskReference(actor, id);
                    case "OUT_OF_SAMPLE" -> outOfSampleReference(actor, id);
                    default -> throw bad("不支持引用该研究任务类型。");
                });
            }
        }
        resolved.sort(Comparator.comparing((ObjectNode row) -> row.path("taskType").asText())
                .thenComparing(row -> row.path("taskId").asText()));
        ArrayNode result = mapper.createArrayNode();
        resolved.forEach(result::add);
        return result;
    }

    private ObjectNode researchJobReference(AuthPrincipal actor, String type, String id) {
        List<ReferenceRow> rows = jdbc.query("""
                SELECT owner_account_id, status, input_digest, algorithm_version, result_json
                FROM quant_research_job WHERE id=? AND task_type=?
                """, (rs, index) -> new ReferenceRow(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getString(4), digestOrNull(rs.getString(5))), id, type);
        ReferenceRow row = rows.stream().findFirst()
                .orElseThrow(() -> unavailable("引用的已登记研究任务不存在或类型不匹配。"));
        if (!actor.accountId().equals(row.owner()) || !"SUCCEEDED".equals(row.status())
                || row.resultDigest() == null) {
            throw unavailable("引用的研究任务尚未成功、没有结果或不属于当前账户。");
        }
        return reference(type, id, row.inputDigest(), row.resultDigest(), row.algorithmVersion());
    }

    private ObjectNode factorTaskReference(AuthPrincipal actor, String id) {
        List<ReferenceRow> rows = jdbc.query("""
                SELECT owner_id, status, input_sha256, code_revision, result_json
                FROM quant_factor_task WHERE id=?
                """, (rs, index) -> new ReferenceRow(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getString(4), digestOrNull(rs.getString(5))), id);
        ReferenceRow row = rows.stream().findFirst()
                .orElseThrow(() -> unavailable("引用的因子挖掘任务不存在。"));
        if (!actor.accountId().equals(row.owner()) || !"COMPLETED".equals(row.status())
                || row.resultDigest() == null) {
            throw unavailable("引用的因子挖掘任务尚未完成、没有结果或不属于当前账户。");
        }
        return reference("FACTOR_MINING", id, row.inputDigest(), row.resultDigest(), row.algorithmVersion());
    }

    private ObjectNode outOfSampleReference(AuthPrincipal actor, String id) {
        List<ReferenceRow> rows = jdbc.query("""
                SELECT t.owner_account_id, c.input_digest, c.result_digest
                FROM quant_oos_task t
                JOIN quant_oos_holdout_claim c ON c.task_id=t.task_id
                JOIN quant_oos_version v ON v.task_id=c.task_id
                    AND v.version_number=c.version_number
                WHERE t.task_id=? AND t.status='COMPLETED' AND c.status='COMPLETED'
                    AND v.status='READY_FOR_HOLDOUT'
                    AND c.input_digest IS NOT NULL AND c.result_digest IS NOT NULL
                    AND c.execution_lock_digest=v.execution_lock_digest
                    AND c.execution_lock_digest IS NOT NULL
                ORDER BY c.version_number DESC LIMIT 1
                """, (rs, index) -> new ReferenceRow(rs.getString(1), "COMPLETED", rs.getString(2),
                QuantOutOfSampleSupport.ALGORITHM_VERSION, rs.getString(3)), id);
        ReferenceRow row = rows.stream().findFirst()
                .orElseThrow(() -> unavailable("引用的样本外验证任务尚无已完成保留期查看的合格证据。"));
        if (!actor.accountId().equals(row.owner())) {
            throw unavailable("引用的样本外验证任务不属于当前账户。");
        }
        return reference("OUT_OF_SAMPLE", id, row.inputDigest(), row.resultDigest(),
                row.algorithmVersion());
    }

    private ObjectNode reference(String type, String id, String inputDigest, String resultDigest,
                                 String algorithmVersion) {
        if (!digest(inputDigest) || !digest(resultDigest) || algorithmVersion == null || algorithmVersion.isBlank()) {
            throw unavailable("引用的研究任务缺少可核验的输入摘要、结果摘要或版本。");
        }
        return mapper.createObjectNode().put("taskType", type).put("taskId", id)
                .put("inputDigest", inputDigest).put("resultDigest", resultDigest)
                .put("algorithmVersion", algorithmVersion).put("verified", true);
    }

    private static boolean digest(String value) {
        return value != null && value.length() == 64 && value.matches("[0-9a-f]{64}");
    }

    private static String digestOrNull(String value) {
        return value == null || value.isBlank() ? null : QuantResearchDigest.sha256(value);
    }

    private QuantResearchJobRepository.JobRow owned(AuthPrincipal actor, String jobId) {
        QuantResearchJobRepository.JobRow row = repository.findById(jobId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "策略竞争任务不存在。"));
        if (!actor.accountId().equals(row.ownerAccountId()) || !TASK_TYPE.equals(row.taskType())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "策略竞争任务不存在。");
        }
        return row;
    }

    private JsonNode replay(AuthPrincipal actor, QuantResearchJobRepository.JobRow existing, String digest) {
        if (!digest.equals(existing.submissionDigest())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "同一幂等键已用于不同的策略竞争输入，请更换幂等键。");
        }
        return detail(actor, existing.id());
    }

    private ObjectNode snapshot(QuantResearchJobRepository.JobRow row, boolean includeInput, boolean includeEvents) {
        ObjectNode result = mapper.createObjectNode();
        result.put("jobId", row.id()).put("taskType", row.taskType())
                .put("status", row.status()).put("statusLabel", statusLabel(row.status()))
                .put("progress", row.progress()).put("message", message(row))
                .put("inputDigest", row.inputDigest()).put("requestDigest", row.requestDigest())
                .put("submissionDigest", row.submissionDigest())
                .put("strategyTemplateId", row.strategyTemplateId())
                .put("strategyVersion", row.strategyVersion())
                .put("algorithmVersion", row.algorithmVersion())
                .put("startingBudget", row.startingBudgetUsdt())
                .put("attempt", row.attempt()).put("cancelRequested", row.cancelRequested())
                .put("terminal", QuantResearchJobRepository.isTerminal(row.status()))
                .put("createdAt", timestamp(row.createdAtMs()))
                .put("updatedAt", timestamp(row.updatedAtMs()));
        if (row.startedAtMs() != null) result.put("startedAt", timestamp(row.startedAtMs()));
        if (row.finishedAtMs() != null) result.put("finishedAt", timestamp(row.finishedAtMs()));
        if (row.error() != null) result.put("error", row.error());
        if (includeInput) result.set("input", readJson(row.inputJson()));
        if (row.resultJson() != null) result.set("result", readJson(row.resultJson()));
        if (includeEvents) {
            ArrayNode events = result.putArray("events");
            for (var event : repository.events(row.id(), 0)) {
                events.addObject().put("id", event.sequence()).put("sequence", event.sequence())
                        .put("type", event.type()).put("occurredAt", timestamp(event.createdAtMs()));
            }
        }
        return result;
    }

    private JsonNode typeSnapshot() {
        var persisted = repository.findTypeSetting(TASK_TYPE);
        boolean typeEnabled = persisted.map(QuantResearchJobRepository.TypeSetting::enabled).orElse(false);
        ObjectNode result = mapper.createObjectNode();
        result.put("jobsEnabled", properties.isEnabled()).put("scheduleEnabled", false);
        ObjectNode type = result.putArray("types").addObject();
        type.put("taskType", TASK_TYPE).put("configured", true)
                .put("enabled", typeEnabled).put("effectiveEnabled", properties.isEnabled() && typeEnabled)
                .put("source", persisted.isPresent() ? "PERSISTED" : "DEFAULT")
                .put("reason", !properties.isEnabled() ? "GLOBAL_DISABLED"
                        : typeEnabled ? "ENABLED" : "TASK_TYPE_DISABLED");
        persisted.ifPresent(value -> type.put("updatedBy", value.updatedBy())
                .put("updatedAt", timestamp(value.updatedAtMs())));
        return result;
    }

    private String message(QuantResearchJobRepository.JobRow row) {
        return switch (row.status()) {
            case "SUCCEEDED" -> "策略竞争完成，仅形成候选记录。";
            case "FAILED" -> "策略竞争失败，请查看失败原因。";
            case "QUEUED" -> "等待策略竞争计算。";
            case "RUNNING" -> "正在比较固定版本候选。";
            default -> row.message();
        };
    }

    private static String statusLabel(String status) {
        return switch (status) {
            case "QUEUED" -> "排队中";
            case "RUNNING" -> "运行中";
            case "SUCCEEDED" -> "已完成";
            case "FAILED" -> "失败";
            case "CANCELLED" -> "已取消";
            default -> status;
        };
    }

    private static String failure(RuntimeException exception) {
        if (exception instanceof ResponseStatusException status && status.getReason() != null
                && !status.getReason().isBlank()) return status.getReason();
        return "策略竞争未完成，请检查冻结输入后重试。";
    }

    private JsonNode readJson(String value) {
        try {
            return mapper.readTree(value);
        } catch (Exception exception) {
            return mapper.createObjectNode().put("unreadable", true);
        }
    }

    private String write(JsonNode value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception exception) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "策略竞争结果序列化失败。", exception);
        }
    }

    private static String timestamp(long millis) {
        return Instant.ofEpochMilli(millis).toString();
    }

    private static void validateInstrument(String instId, JsonNode spec, BigDecimal unit) {
        if (spec == null || !spec.isObject() || !instId.equals(spec.path("instId").asText())
                || !"linear".equals(spec.path("ctType").asText())
                || !"USDT".equals(spec.path("settleCcy").asText())
                || !instId.substring(0, instId.indexOf('-')).equals(spec.path("ctValCcy").asText())) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "公开合约规格与所选 USDT 线性合约不匹配。");
        }
        if (!"live".equals(spec.path("state").asText())) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "所选 OKX 合约当前不可交易，暂不能比较。");
        }
        for (String key : new String[]{"ctVal", "tickSz", "lotSz", "minSz"}) {
            JsonNode value = spec.path(key);
            if (!value.isNumber() || !Double.isFinite(value.doubleValue()) || value.decimalValue().signum() <= 0) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "公开合约规格缺少有效的面值、精度或最小张数。");
            }
        }
        if (unit.compareTo(spec.path("minSz").decimalValue()) < 0
                || unit.remainder(spec.path("lotSz").decimalValue()).signum() != 0) {
            throw bad("每策略单位张数必须满足所选合约的最小张数和数量步长。");
        }
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static ResponseStatusException unavailable(String message) {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, message);
    }

    private record Prepared(ObjectNode payload, String baselineId, String strategyVersion, BigDecimal capital) { }

    private record ReferenceRow(String owner, String status, String inputDigest,
                                String algorithmVersion, String resultDigest) { }

    private record EvidenceRow(String owner, String taskStatus, String versionStatus,
                               String inputDigest, String versionKey, String resultDigest,
                               String planJson) { }
}
