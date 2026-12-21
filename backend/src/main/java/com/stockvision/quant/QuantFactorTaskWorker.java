package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Single-threaded, lease-based factor search worker. It never reads trading credentials or account state. */
@Component
public class QuantFactorTaskWorker {
    private static final Logger log = LoggerFactory.getLogger(QuantFactorTaskWorker.class);
    private static final Set<String> TERMINAL_TRIAL_STATUSES = Set.of(
            "CANDIDATE", "ELIMINATED", "FAILED", "TIMED_OUT", "BUDGET_EXHAUSTED", "DUPLICATE_REUSED");
    private static final Set<String> PYTHON_TRIAL_STATUSES = Set.of(
            "CANDIDATE", "ELIMINATED", "FAILED", "TIMED_OUT", "BUDGET_EXHAUSTED");
    private static final String INPUT_UNAVAILABLE = "冻结输入中该市场已收盘行情不可用，未参与计算。";

    private final QuantFactorTaskStore store;
    private final QuantFactorTaskService service;
    private final QuantFactorScanService history;
    private final QuantServiceClient quant;
    private final QuantFactorTaskProperties properties;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final String workerId;

    @Autowired
    public QuantFactorTaskWorker(QuantFactorTaskStore store, QuantFactorTaskService service,
                                 QuantFactorScanService history, QuantServiceClient quant,
                                 QuantFactorTaskProperties properties, ObjectMapper mapper) {
        this(store, service, history, quant, properties, mapper, Clock.systemUTC(),
                "factor-worker-" + UUID.randomUUID());
    }

    QuantFactorTaskWorker(QuantFactorTaskStore store, QuantFactorTaskService service,
                          QuantFactorScanService history, QuantServiceClient quant,
                          QuantFactorTaskProperties properties, ObjectMapper mapper, Clock clock,
                          String workerId) {
        this.store = store;
        this.service = service;
        this.history = history;
        this.quant = quant;
        this.properties = properties;
        this.mapper = mapper;
        this.clock = clock;
        this.workerId = workerId;
    }

    @Scheduled(initialDelayString = "${coinscope.factor-tasks.initial-delay-ms:15000}",
            fixedDelayString = "${coinscope.factor-tasks.scan-delay-ms:5000}",
            scheduler = "quantFactorTaskScheduler")
    public void runScheduledOnce() {
        if (!properties.isEnabled()) return;
        try {
            service.ensureScheduledTask(clock.millis());
        } catch (RuntimeException failure) {
            log.warn("因子自动挖掘定时登记失败：{}", failure.getMessage());
        }
        runWorkerOnce();
    }

    public void runWorkerOnce() {
        if (!properties.isEnabled()) return;
        for (var cancelled : store.cancelledWithExpiredLease(clock.millis())) {
            if (cancelled.leaseOwner() != null) finishCancelled(cancelled, cancelled.leaseOwner());
        }
        for (var exhausted : store.exhaustedLeases(clock.millis())) {
            failOrRetry(exhausted.id(), exhausted.leaseOwner(), exhausted.attempt(),
                    new AttemptsExhausted("Worker 连续中断，已达到最大尝试次数。"));
        }
        for (var candidate : store.claimable(clock.millis(), properties.getMaxAttempts())) {
            long now = clock.millis();
            String lease = workerId + ":" + UUID.randomUUID();
            if (store.claimTask(candidate.id(), lease, now, safeAdd(now, properties.getLeaseMs())) != 1) continue;
            var claimed = store.findTask(candidate.id()).orElse(null);
            if (claimed == null) return;
            execute(claimed, lease, now);
            return;
        }
    }

    void execute(QuantFactorTaskStore.TaskRow claimed, String lease, long attemptStartedAt) {
        long deadline = safeAdd(attemptStartedAt, properties.getMaxDurationMs());
        try {
            store.addEvent(claimed.id(), "CLAIMED", "Worker 已取得任务租约。",
                    json(Map.of("attempt", claimed.attempt(), "leaseOwner", lease)), attemptStartedAt);
            var task = store.findTask(claimed.id()).orElseThrow();
            if (task.cancelRequested()) {
                finishCancelled(task, lease);
                return;
            }
            task = freezeSnapshot(task, lease, attemptStartedAt);
            requireCompatibleVersion(task);
            registerHypotheses(task, lease);
            task = store.findTask(task.id()).orElseThrow();
            JsonNode snapshot = mapper.readTree(task.snapshotJson());
            if (snapshot.path("series").isEmpty()) {
                throw new NonRetryableFailure("冻结输入中没有可用的已收盘行情。");
            }
            var declaredHypotheses = service.hypotheses(task, task.inputSha256());
            int planUpdated = store.setTaskPlan(task.id(), lease, task.attempt(),
                    service.taskPlanSha(task, task.inputSha256(), declaredHypotheses), clock.millis());
            if (planUpdated != 1) {
                var current = store.findTask(task.id()).orElseThrow();
                if (!isLeaseOwner(current, lease, claimed.attempt())) throw new LeaseLost();
                throw new NonRetryableFailure("任务计划摘要与当前预注册假设不一致，拒绝续算。");
            }
            var hypotheses = hypothesesByKey(declaredHypotheses);
            var available = instrumentIds(snapshot);
            markUnavailableTrials(task, lease, available, hypotheses);
            int total = store.trials(task.id()).size();
            store.addEvent(task.id(), "HYPOTHESES_REGISTERED",
                    "已登记全部预先声明的因子假设，共 " + total + " 项。",
                    json(Map.of("total", total, "availableMarkets", available.size(),
                            "maxHypotheses", service.effectiveMaxHypotheses())), clock.millis());

            Set<String> completedGroups = new HashSet<>();
            for (var initial : store.trials(task.id())) {
                if (TERMINAL_TRIAL_STATUSES.contains(initial.status())) continue;
                var hypothesis = hypotheses.get(initial.hypothesisKey());
                if (hypothesis == null) throw new NonRetryableFailure("任务试验与预先声明假设不一致。");
                String group = groupKey(hypothesis);
                if (!completedGroups.add(group)) continue;
                long now = clock.millis();
                task = store.findTask(task.id()).orElseThrow();
                if (!isLeaseOwner(task, lease, claimed.attempt())) return;
                if (task.cancelRequested()) {
                    store.markRemainingTrials(task.id(), lease, task.attempt(), "FAILED", "任务已取消。", now);
                    finishClaimed(task, lease, "CANCELLED", null, null, null, "任务已取消。", clock.millis());
                    return;
                }
                if (!task.enabled()) {
                    store.markRemainingTrials(task.id(), lease, task.attempt(), "FAILED", "任务已停用。", now);
                    finishClaimed(task, lease, "CANCELLED", null, null, "DISABLED", "任务已停用。", clock.millis());
                    return;
                }
                if (now >= deadline) {
                    store.markRemainingTrials(task.id(), lease, task.attempt(), "TIMED_OUT",
                            "超过任务计算时长上限，未继续执行。", now);
                    break;
                }
                if (store.heartbeat(task.id(), lease, task.attempt(),
                        safeAdd(now, properties.getLeaseMs()), now) != 1) return;
                var groupTrials = groupTrials(store.trials(task.id()), hypothesis, hypotheses);
                String stop = executeHypothesisGroup(task, lease, snapshot, groupTrials, hypothesis, deadline);
                if (stop != null) {
                    store.markRemainingTrials(task.id(), lease, task.attempt(), stop,
                            "BUDGET_EXHAUSTED".equals(stop)
                                    ? "搜索预算已用尽，剩余假设停止计分。"
                                    : "计算时限已用尽，剩余假设停止计分。", clock.millis());
                    break;
                }
            }
            completeTask(task.id(), lease, claimed.attempt());
        } catch (LeaseLost leaseLost) {
            log.debug("因子任务租约已失效，放弃迟到写入：{}", claimed.id());
        } catch (Exception failure) {
            failOrRetry(claimed.id(), lease, claimed.attempt(), failure);
        }
    }

    private QuantFactorTaskStore.TaskRow freezeSnapshot(QuantFactorTaskStore.TaskRow task, String lease, long now) {
        if (task.snapshotJson() != null && task.inputSha256() != null) return task;
        JsonNode request = service.parseOrNull(task.requestJson());
        var prepared = history.prepareSnapshot(request, task.closedThrough());
        String snapshotJson = service.json(prepared.snapshot());
        String unavailableJson = service.json(prepared.unavailable());
        String inputSha = service.canonicalSha(prepared.snapshot());
        long closedThrough = prepared.snapshot().path("closedThrough").asLong();
        long at = clock.millis();
        if (store.setSnapshot(task.id(), lease, task.attempt(), inputSha, closedThrough, snapshotJson,
                unavailableJson, at) != 1) throw new LeaseLost();
        store.addEvent(task.id(), "INPUT_FROZEN", "已冻结同一收盘边界内的输入行情。",
                json(Map.of("inputSha256", inputSha, "closedThrough", closedThrough,
                        "series", prepared.snapshot().path("series").size(),
                        "unavailable", prepared.unavailable().size())), at);
        return store.findTask(task.id()).orElseThrow();
    }

    private void requireCompatibleVersion(QuantFactorTaskStore.TaskRow task) {
        if (task.methodVersion() != QuantFactorTaskService.METHOD_VERSION
                || task.searchVersion() != QuantFactorTaskService.SEARCH_VERSION) {
            throw new NonRetryableFailure(
                    "任务研究版本与当前因子扫描实现不兼容，保留冻结证据并停止续算。");
        }
    }

    private void registerHypotheses(QuantFactorTaskStore.TaskRow task, String lease) {
        if (!store.trials(task.id()).isEmpty()) return;
        long now = clock.millis();
        Set<String> available = instrumentIds(service.parseOrNull(task.snapshotJson()));
        var hypotheses = service.hypotheses(task, task.inputSha256());
        int max = service.effectiveMaxHypotheses();
        int budgeted = 0;
        var rows = new ArrayList<QuantFactorTaskStore.NewTrial>(hypotheses.size());
        for (int index = 0; index < hypotheses.size(); index++) {
            var item = hypotheses.get(index);
            String status;
            String reason;
            boolean consumesBudget = false;
            if (!available.contains(item.instId())) {
                status = "FAILED";
                reason = INPUT_UNAVAILABLE;
            } else if (budgeted < max) {
                status = "PENDING";
                reason = null;
                consumesBudget = true;
                budgeted++;
            } else {
                status = "BUDGET_EXHAUSTED";
                reason = "达到 maxHypotheses 搜索预算上限，未执行计分。";
            }
            rows.add(new QuantFactorTaskStore.NewTrial(index, item.evaluationKey(), item.hypothesisKey(),
                    item.formulaId(), item.formulaVersion(), item.formulaExpression(), item.lookbackBars(),
                    item.direction(), item.costBps(), item.instId(), item.source(), item.applicableMarket(),
                    item.predictionTarget(), item.invalidationCondition(), status, reason, consumesBudget, now));
        }
        store.insertTrials(task.id(), rows);
        store.updateProgress(task.id(), lease, task.attempt(), terminalCount(store.trials(task.id())),
                rows.size(), now);
    }

    private void markUnavailableTrials(QuantFactorTaskStore.TaskRow task, String lease, Set<String> available,
                                       Map<String, QuantFactorTaskService.Hypothesis> hypotheses) {
        for (var trial : store.trials(task.id())) {
            if (!"PENDING".equals(trial.status()) || available.contains(trial.instId())) continue;
            persistTrial(task, lease, trial, "FAILED", "INPUT", INPUT_UNAVAILABLE, null, null, null,
                    trial.invalidationCondition(), null);
        }
    }

    private String executeHypothesisGroup(QuantFactorTaskStore.TaskRow task, String lease, JsonNode snapshot,
                                          List<QuantFactorTaskStore.TrialRow> group,
                                          QuantFactorTaskService.Hypothesis hypothesis, long deadline) {
        var owned = new ArrayList<OwnedTrial>();
        for (var trial : group) {
            if (!"PENDING".equals(trial.status())) continue;
            long now = clock.millis();
            String ownerToken = lease + ":" + trial.trialOrder();
            long evaluationLease = safeAdd(now, Math.max(properties.getLeaseMs(), properties.getMaxDurationMs()));
            var claim = store.claimEvaluation(trial.evaluationKey(), task.id(), ownerToken, evaluationLease, now);
            if (!claim.owned()) {
                reuseEvaluation(task, lease, trial, claim.existing(), now);
            } else {
                owned.add(new OwnedTrial(trial, ownerToken));
            }
        }
        if (owned.isEmpty()) return null;
        long remaining = deadline - clock.millis();
        if (remaining <= 0) {
            failOwned(task, lease, owned, "TIMED_OUT", "DEADLINE", "任务计算时长已用尽。", null);
            return "TIMED_OUT";
        }
        int maxTrials = owned.size();
        JsonNode response;
        try {
            ObjectNode request = mapper.createObjectNode();
            request.set("snapshot", snapshot);
            request.put("searchVersion", QuantFactorTaskService.SEARCH_VERSION);
            request.put("familySize", task.progressTotal());
            request.put("alpha", QuantFactorTaskService.ALPHA);
            request.put("maxWallMs", remaining);
            ObjectNode budget = request.putObject("budget");
            budget.put("maxTrials", maxTrials);
            budget.put("remainingMs", remaining);
            ArrayNode targets = request.putArray("targetInstIds");
            owned.stream().map(item -> item.trial().instId()).distinct().forEach(targets::add);
            ObjectNode item = request.putArray("hypotheses").addObject();
            item.put("formulaId", hypothesis.formulaId());
            item.put("formulaVersion", hypothesis.formulaVersion());
            item.put("lookback", hypothesis.lookbackBars());
            item.put("direction", hypothesis.direction());
            item.put("costBps", hypothesis.costBps());
            response = quant.factorSearch(request);
        } catch (Exception failure) {
            boolean timedOut = timeout(failure);
            String status = timedOut ? "TIMED_OUT" : "FAILED";
            String code = timedOut ? "TRIAL_TIMEOUT" : "COMPUTE_FAILED";
            String reason = timedOut ? "因子计算超过任务剩余时限。"
                    : safeMessage(failure, "因子计算服务调用失败。");
            failOwned(task, lease, owned, status, "COMPUTE", reason, code);
            return timedOut ? "TIMED_OUT" : null;
        }
        EvidenceValidation validation = validateGroupResponse(task, hypothesis, owned, snapshot, response);
        if (validation.error() != null) {
            for (var item : owned) {
                store.failEvaluation(item.trial().evaluationKey(), item.ownerToken(), "EVIDENCE_INVALID",
                        validation.error(), clock.millis());
            }
            for (var item : owned) {
                persistTrial(task, lease, item.trial(), "FAILED", "VALIDATION", validation.error(), null,
                        null, null, item.trial().invalidationCondition(), service.json(response));
                store.addEvent(task.id(), "TRIAL_FINISHED", "因子证据校验失败。",
                        json(Map.of("hypothesisKey", item.trial().hypothesisKey(), "status", "FAILED",
                                "reason", validation.error())), clock.millis());
            }
            throw new NonRetryableFailure(validation.error());
        }
        JsonNode leakage = response.path("leakageCheck");
        if (store.heartbeat(task.id(), lease, task.attempt(),
                safeAdd(clock.millis(), properties.getLeaseMs()), clock.millis()) != 1) throw new LeaseLost();
        store.recordResearchEvidence(task.id(), lease, task.attempt(), response.path("planSha256").asText(null),
                service.json(leakage), clock.millis());
        String stop = null;
        for (var item : owned) {
            JsonNode evidence = validation.trials().get(item.trial().evaluationKey());
            JsonNode enriched = enrich(evidence, response);
            String status = evidence.path("status").asText();
            String stage = evidence.path("stage").asText(null);
            String reason = evidence.path("reason").asText(null);
            String relation = null;
            if ("CANDIDATE".equals(status)) {
                var overlap = findPriorHoldoutOverlap(task, item.trial(), enriched);
                if (overlap != null) {
                    enriched = markOverlappingHoldout(enriched, overlap);
                    status = "DUPLICATE_REUSED";
                    stage = "DEDUPLICATION";
                    reason = "OVERLAPPING_HOLDOUT_NOT_INDEPENDENT";
                    relation = "OVERLAPS_TASK:" + overlap.taskId();
                }
            }
            String resultJson = service.json(enriched);
            if ("CANDIDATE".equals(status) || "ELIMINATED".equals(status)) {
                if (store.completeEvaluation(item.trial().evaluationKey(), item.ownerToken(), resultJson,
                        clock.millis()) != 1) throw new LeaseLost();
            } else if ("DUPLICATE_REUSED".equals(status)) {
                if (store.completeEvaluation(item.trial().evaluationKey(), item.ownerToken(), resultJson,
                        clock.millis()) != 1) throw new LeaseLost();
            } else {
                store.failEvaluation(item.trial().evaluationKey(), item.ownerToken(),
                        "TIMED_OUT".equals(status) ? "TRIAL_TIMEOUT" : "NOT_SCORED",
                        evidence.path("reason").asText("该假设未形成有效计分。"), clock.millis());
            }
            persistTrial(task, lease, item.trial(), status, stage, reason,
                    "DUPLICATE_REUSED".equals(status) ? null : score(enriched),
                    evidence.has("costAdjustedContribution")
                            ? service.json(evidence.get("costAdjustedContribution")) : null,
                    relation, evidence.path("invalidationCondition").asText(null), resultJson);
            store.addEvent(task.id(), "TRIAL_FINISHED", "假设计分已持久化。",
                    json(Map.of("hypothesisKey", item.trial().hypothesisKey(), "status", status,
                            "independentHoldout", enriched.path("independentHoldout").asBoolean(false))),
                    clock.millis());
            if ("TIMED_OUT".equals(status)) stop = "TIMED_OUT";
            else if ("BUDGET_EXHAUSTED".equals(status) && stop == null) stop = "BUDGET_EXHAUSTED";
        }
        for (var evidence : validation.trials().values()) {
            if ("BUDGET_EXHAUSTED".equals(evidence.path("status").asText()) && stop == null) {
                stop = "BUDGET_EXHAUSTED";
            }
        }
        return stop;
    }

    private void failOwned(QuantFactorTaskStore.TaskRow task, String lease, List<OwnedTrial> owned,
                           String status, String stage, String reason, String evaluationCode) {
        for (var item : owned) {
            store.failEvaluation(item.trial().evaluationKey(), item.ownerToken(),
                    evaluationCode == null ? "NOT_SCORED" : evaluationCode, reason, clock.millis());
            persistTrial(task, lease, item.trial(), status, stage, reason, null, null, null,
                    item.trial().invalidationCondition(), null);
            store.addEvent(task.id(), "TRIAL_FINISHED", "假设计算未完成。",
                    json(Map.of("hypothesisKey", item.trial().hypothesisKey(), "status", status,
                            "reason", reason)), clock.millis());
        }
    }

    private void reuseEvaluation(QuantFactorTaskStore.TaskRow task, String lease,
                                 QuantFactorTaskStore.TrialRow trial,
                                 QuantFactorTaskStore.EvaluationRow existing, long now) {
        boolean sameTask = task.id().equals(existing.taskId());
        if ("COMPLETE".equals(existing.status()) && sameTask) {
            JsonNode recovered = service.parseOrNull(existing.resultJson());
            if (recovered.isObject()) {
                ObjectNode copy = ((ObjectNode) recovered).deepCopy();
                copy.put("evidenceUse", "SAME_TASK_RECOVERY");
                copy.put("recoveredFromEvaluation", true);
                copy.put("independentHoldout", evidenceBoolean(copy, "independentHoldout"));
                recovered = copy;
            }
            JsonNode evidence = recovered;
            String status = evidence.path("status").asText("ELIMINATED");
            if (!Set.of("CANDIDATE", "ELIMINATED", "DUPLICATE_REUSED").contains(status)) status = "ELIMINATED";
            recordEvidenceIfPresent(task, lease, evidence);
            persistTrial(task, lease, trial, status, evidence.path("stage").asText(null),
                    evidence.path("reason").asText(null), score(evidence),
                    evidence.has("costAdjustedContribution")
                            ? service.json(evidence.get("costAdjustedContribution")) : null,
                    "RECOVERED_FROM_EVALUATION", evidence.path("invalidationCondition").asText(null),
                    service.json(evidence));
            store.addEvent(task.id(), "EVALUATION_RECOVERED", "复用本任务已完成的同一假设计分。",
                    json(Map.of("hypothesisKey", trial.hypothesisKey())), now);
            return;
        }
        if ("RUNNING".equals(existing.status())) {
            String relation = "IN_FLIGHT_TASK:" + existing.taskId();
            persistTrial(task, lease, trial, "FAILED", "DEDUPLICATION",
                    "相同冻结输入和假设正在另一任务计分，本次不重复计分并保留失败记录。",
                    null, null, relation, trial.invalidationCondition(), null);
            store.addEvent(task.id(), "DUPLICATE_IN_FLIGHT", "同一假设正在另一任务计分，本次未重复调用 Python。",
                    json(Map.of("hypothesisKey", trial.hypothesisKey(), "evaluationTask", existing.taskId())), now);
            return;
        }
        JsonNode evidence = service.parseOrNull(existing.resultJson());
        ObjectNode reused = mapper.createObjectNode();
        reused.put("schemaVersion", 1);
        reused.put("status", "DUPLICATE_REUSED");
        reused.put("stage", "DEDUPLICATION");
        reused.put("reason", "REUSED_NOT_INDEPENDENT_HOLDOUT");
        reused.put("evidenceUse", "REUSED_NOT_INDEPENDENT");
        reused.put("rawMetricsReused", true);
        reused.put("derivedDecisionRecomputedForCurrentTask", false);
        reused.put("independentHoldout", false);
        reused.put("sourceTaskId", existing.taskId());
        reused.put("sourceEvaluationKey", existing.evaluationKey());
        reused.put("sourceStatus", evidence.path("status").asText(null));
        reused.put("sourceReason", evidence.path("reason").asText(null));
        if (evidence.has("rawMetricsKey")) reused.set("rawMetricsKey", evidence.get("rawMetricsKey"));
        if (evidence.has("selectionPolicy")) reused.set("selectionPolicy", evidence.get("selectionPolicy"));
        reused.set("sourceResult", evidence);
        String relation = "DUPLICATE_OF_TASK:" + existing.taskId();
        String reason = "相同冻结输入、试验族和阈值下的计分已存在；仅引用原始结果，不作为本任务新的独立保留期。";
        persistTrial(task, lease, trial, "DUPLICATE_REUSED", "DEDUPLICATION", reason, null,
                null, relation, trial.invalidationCondition(), service.json(reused));
        store.addEvent(task.id(), "DUPLICATE_REUSED", "同一假设计分已存在，未再次调用 Python。",
                json(Map.of("hypothesisKey", trial.hypothesisKey(), "evaluationTask", existing.taskId(),
                        "evaluationStatus", existing.status(), "independentHoldout", false,
                        "evidenceUse", "REUSED_NOT_INDEPENDENT")), now);
    }

    private static boolean evidenceBoolean(JsonNode evidence, String field) {
        return evidence.path(field).isBoolean() && evidence.path(field).asBoolean();
    }

    private void recordEvidenceIfPresent(QuantFactorTaskStore.TaskRow task, String lease, JsonNode evidence) {
        if (evidence.path("leakageCheck").isMissingNode() || evidence.path("leakageCheck").isNull()) return;
        store.recordResearchEvidence(task.id(), lease, task.attempt(), evidence.path("planSha256").asText(null),
                service.json(evidence.get("leakageCheck")), clock.millis());
    }

    private EvidenceValidation validateGroupResponse(QuantFactorTaskStore.TaskRow task,
                                                     QuantFactorTaskService.Hypothesis hypothesis,
                                                     List<OwnedTrial> owned,
                                                     JsonNode snapshot, JsonNode response) {
        if (response == null || !response.isObject() || !response.path("trials").isArray()) {
            return EvidenceValidation.failed("Python 因子搜索响应不完整。");
        }
        if (!response.path("planSha256").isTextual() || response.path("planSha256").asText().isBlank()) {
            return EvidenceValidation.failed("Python 响应缺少 planSha256。");
        }
        if (!response.path("inputSha256").isTextual()
                || !response.path("inputSha256").asText().equals(task.inputSha256())) {
            return EvidenceValidation.failed("Python 输入摘要与 Java 冻结输入不一致。");
        }
        if (!response.path("methodVersion").isNumber()
                || response.path("methodVersion").asInt() != task.methodVersion()) {
            return EvidenceValidation.failed("Python 方法版本与任务声明不一致。");
        }
        if (!response.path("searchVersion").isNumber()
                || response.path("searchVersion").asInt() != task.searchVersion()) {
            return EvidenceValidation.failed("Python 搜索版本与任务声明不一致。");
        }
        if (!selectionEvidenceValid(task, response)) {
            return EvidenceValidation.failed("Python 试验族、阈值、判定政策或分桶规则与任务声明不一致。");
        }
        JsonNode leakage = response.path("leakageCheck");
        if (!leakage.isObject() || !leakage.path("passed").asBoolean(false)
                || leakage.path("overlap").asBoolean(true)
                || !leakage.path("developmentEndsBeforeHoldout").asBoolean(false)
                || leakage.path("selectionUsesHoldout").asBoolean(true)
                || !leakage.path("holdoutReadOnlyAfterDevelopmentGate").asBoolean(false)) {
            return EvidenceValidation.failed("Python 跨时间泄漏检查未通过或缺失。");
        }
        Set<String> available = instrumentIds(snapshot);
        Map<String, QuantFactorTaskStore.TrialRow> expected = new LinkedHashMap<>();
        for (var item : owned) {
            var trial = item.trial();
            if (available.contains(trial.instId())) expected.put(trial.evaluationKey(), trial);
        }
        Map<String, JsonNode> actual = new LinkedHashMap<>();
        for (JsonNode trial : response.path("trials")) {
            String key = trial.path("evaluationKey").asText("");
            if (key.isBlank() || actual.put(key, trial) != null) {
                return EvidenceValidation.failed("Python trial evaluationKey 缺失或重复。");
            }
            var registered = expected.get(key);
            if (registered == null) return EvidenceValidation.failed("Python 返回了未预注册或多余市场的 trial。");
            String hypothesisKey = trial.path("hypothesisKey").asText(trial.path("hypothesisId").asText(""));
            if (!registered.hypothesisKey().equals(hypothesisKey)) {
                return EvidenceValidation.failed("Python hypothesisKey 与预注册假设不一致。");
            }
            String expectedRawMetricsKey = QuantFactorTaskService.sha256(
                    task.inputSha256() + "|" + registered.hypothesisKey());
            if (!expectedRawMetricsKey.equals(trial.path("rawMetricsKey").asText(""))) {
                return EvidenceValidation.failed("Python rawMetricsKey 与预注册假设不一致。");
            }
            if (!selectionPolicyMatches(task, trial.path("selectionPolicy"))) {
                return EvidenceValidation.failed("Python trial 缺少与当前任务一致的 selectionPolicy。");
            }
            if (!Set.of("CANDIDATE", "ELIMINATED", "TIMED_OUT", "BUDGET_EXHAUSTED", "FAILED")
                    .contains(trial.path("status").asText(""))) {
                return EvidenceValidation.failed("Python trial 状态不在白名单内。");
            }
            String status = trial.path("status").asText();
            if (Set.of("CANDIDATE", "ELIMINATED").contains(status)
                    && (!trial.path("evidenceSummary").isObject()
                    || !costEvidencePresent(trial.path("development")))) {
                return EvidenceValidation.failed("Python 有效计分缺少分桶规则、有效样本或结果摘要。");
            }
            if ("CANDIDATE".equals(status) && !costEvidencePresent(trial.path("holdout"))) {
                return EvidenceValidation.failed("Python 候选缺少独立保留期成本证据。");
            }
            if (!registered.hypothesisKey().startsWith(hypothesis.formulaId() + ":")) {
                return EvidenceValidation.failed("Python 响应与当前公式假设不一致。");
            }
            if (!registered.budgeted() && !"BUDGET_EXHAUSTED".equals(trial.path("status").asText())) {
                return EvidenceValidation.failed("Python 越过 maxHypotheses 预算返回了计分结果。");
            }
        }
        if (!actual.keySet().equals(expected.keySet())) {
            return EvidenceValidation.failed("Python 返回 trial 缺失，未覆盖全部预注册可用市场。");
        }
        return new EvidenceValidation(actual, null);
    }

    private boolean selectionEvidenceValid(QuantFactorTaskStore.TaskRow task, JsonNode response) {
        JsonNode plan = response.path("plan");
        JsonNode summary = response.path("resultSummary");
        if (!plan.isObject() || !summary.isObject()
                || plan.path("familySize").asInt(-1) != task.progressTotal()
                || Double.compare(plan.path("alpha").asDouble(Double.NaN),
                QuantFactorTaskService.ALPHA) != 0
                || plan.path("decisionPolicyVersion").asInt(-1)
                != QuantFactorTaskService.DECISION_POLICY_VERSION
                || !QuantFactorTaskService.BUCKET_RULE.equals(
                plan.path("bucketRule").path("method").asText(""))
                || summary.path("familySize").asInt(-1) != task.progressTotal()
                || Double.compare(summary.path("alpha").asDouble(Double.NaN),
                QuantFactorTaskService.ALPHA) != 0
                || summary.path("decisionPolicyVersion").asInt(-1)
                != QuantFactorTaskService.DECISION_POLICY_VERSION
                || !QuantFactorTaskService.BUCKET_RULE.equals(
                summary.path("bucketRule").path("method").asText(""))) {
            return false;
        }
        return selectionPolicyMatches(task, response.path("selectionPolicy"));
    }

    private boolean selectionPolicyMatches(QuantFactorTaskStore.TaskRow task, JsonNode policy) {
        return policy.isObject()
                && policy.path("familySize").asInt(-1) == task.progressTotal()
                && Double.compare(policy.path("alpha").asDouble(Double.NaN),
                QuantFactorTaskService.ALPHA) == 0
                && policy.path("decisionPolicyVersion").asInt(-1)
                == QuantFactorTaskService.DECISION_POLICY_VERSION
                && policy.path("minimumSelectionSamples").asInt(-1)
                == QuantFactorTaskService.MIN_SELECTION_SAMPLES
                && QuantFactorTaskService.BUCKET_RULE.equals(
                policy.path("bucketRule").path("method").asText(""));
    }

    private boolean costEvidencePresent(JsonNode segment) {
        if (!segment.isObject()) return false;
        JsonNode evidence = segment.path("costEvidence");
        return evidence.isObject()
                && evidence.path("totalSamples").isIntegralNumber()
                && evidence.path("effectiveSamples").isIntegralNumber()
                && QuantFactorTaskService.BUCKET_RULE.equals(
                evidence.path("bucketRule").path("method").asText(""))
                && evidence.path("resultSummary").isObject()
                && evidence.path("resultSha256").asText("").length() == 64;
    }

    private JsonNode enrich(JsonNode evidence, JsonNode response) {
        ObjectNode copy = evidence.isObject() ? ((ObjectNode) evidence).deepCopy() : mapper.createObjectNode();
        copy.set("leakageCheck", response.path("leakageCheck"));
        copy.put("planSha256", response.path("planSha256").asText());
        copy.put("searchResponseMethodVersion", response.path("methodVersion").asInt());
        return copy;
    }

    private HoldoutOverlap findPriorHoldoutOverlap(QuantFactorTaskStore.TaskRow task,
                                                   QuantFactorTaskStore.TrialRow trial, JsonNode evidence) {
        JsonNode current = evidence.path("holdout").path("sampleWindow");
        if (!current.isObject() || !current.path("firstOutcomeAtMs").isNumber()
                || !current.path("lastOutcomeAtMs").isNumber()) return null;
        long currentStart = current.path("firstOutcomeAtMs").asLong();
        long currentEnd = current.path("lastOutcomeAtMs").asLong();
        String bar = current.path("bar").asText("");
        for (var previous : store.priorIndependentCandidates(trial.hypothesisKey(), task.id())) {
            JsonNode previousEvidence = service.parseOrNull(previous.resultJson());
            JsonNode source = previousEvidence.path("holdout").path("sampleWindow");
            if (!source.isObject() || !bar.equals(source.path("bar").asText(""))
                    || !source.path("firstOutcomeAtMs").isNumber()
                    || !source.path("lastOutcomeAtMs").isNumber()) continue;
            long sourceStart = source.path("firstOutcomeAtMs").asLong();
            long sourceEnd = source.path("lastOutcomeAtMs").asLong();
            if (currentStart <= sourceEnd && sourceStart <= currentEnd) {
                return new HoldoutOverlap(previous.taskId(), source);
            }
        }
        return null;
    }

    private JsonNode markOverlappingHoldout(JsonNode evidence, HoldoutOverlap overlap) {
        ObjectNode copy = ((ObjectNode) evidence).deepCopy();
        copy.put("status", "DUPLICATE_REUSED");
        copy.put("stage", "DEDUPLICATION");
        copy.put("reason", "OVERLAPPING_HOLDOUT_NOT_INDEPENDENT");
        copy.put("evidenceUse", "RECOMPUTED_OVERLAP_NOT_INDEPENDENT");
        copy.put("independentHoldout", false);
        copy.put("holdoutOverlap", true);
        copy.put("overlapSourceTaskId", overlap.taskId());
        copy.set("overlapSourceWindow", overlap.window());
        if (copy.path("evidenceSummary").isObject()) {
            ObjectNode summary = (ObjectNode) copy.path("evidenceSummary").deepCopy();
            summary.put("status", "DUPLICATE_REUSED");
            summary.put("stage", "DEDUPLICATION");
            summary.put("reason", "OVERLAPPING_HOLDOUT_NOT_INDEPENDENT");
            summary.put("independentHoldout", false);
            summary.put("holdoutOverlap", true);
            summary.put("overlapSourceTaskId", overlap.taskId());
            summary.remove("decisionSha256");
            summary.put("decisionSha256", service.canonicalSha(summary));
            copy.set("evidenceSummary", summary);
        }
        return copy;
    }

    private void persistTrial(QuantFactorTaskStore.TaskRow task, String lease,
                              QuantFactorTaskStore.TrialRow trial, String status, String stage, String reason,
                              Double score, String contribution, String relation, String invalidation,
                              String resultJson) {
        long now = clock.millis();
        if (store.updateTrial(task.id(), trial.trialOrder(), lease, task.attempt(), status, stage, reason, score,
                contribution, relation, invalidation, resultJson, null, now) != 1) throw new LeaseLost();
        var current = store.trials(task.id());
        if (store.updateProgress(task.id(), lease, task.attempt(), terminalCount(current), current.size(), now) != 1) {
            throw new LeaseLost();
        }
    }

    private void completeTask(String taskId, String lease, int claimedAttempt) {
        var task = store.findTask(taskId).orElseThrow();
        if (!lease.equals(task.leaseOwner())) return;
        if (task.cancelRequested()) {
            store.markRemainingTrials(taskId, lease, claimedAttempt, "FAILED", "任务已取消。", clock.millis());
            finishClaimed(task, lease, "CANCELLED", null, task.leakageCheckJson(), null, "任务已取消。",
                    clock.millis());
            return;
        }
        var trials = store.trials(taskId);
        long pending = trials.stream().filter(item -> !TERMINAL_TRIAL_STATUSES.contains(item.status())).count();
        if (pending > 0) throw new IllegalStateException("仍有未进入终态的预注册假设：" + pending);
        String planSha = task.planSha256();
        JsonNode leakage = service.parseOrNull(task.leakageCheckJson());
        JsonNode bucketRule = null;
        for (var trial : trials) {
            JsonNode evidence = service.parseOrNull(trial.resultJson());
            if (planSha == null && evidence.path("planSha256").isTextual()) {
                planSha = evidence.path("planSha256").asText();
            }
            if (leakage.isNull() && evidence.path("leakageCheck").isObject()) {
                leakage = evidence.path("leakageCheck");
            }
            if (bucketRule == null) {
                JsonNode candidate = evidence.path("development").path("costEvidence").path("bucketRule");
                if (!candidate.isObject()) {
                    candidate = evidence.path("holdout").path("costEvidence").path("bucketRule");
                }
                if (!candidate.isObject()) {
                    candidate = evidence.path("sourceResult").path("development")
                            .path("costEvidence").path("bucketRule");
                }
                if (!candidate.isObject()) {
                    candidate = evidence.path("sourceResult").path("holdout")
                            .path("costEvidence").path("bucketRule");
                }
                if (candidate.isObject()) bucketRule = candidate.deepCopy();
            }
        }
        ObjectNode result = mapper.createObjectNode();
        result.put("schemaVersion", 1);
        result.put("methodVersion", task.methodVersion());
        result.put("searchVersion", task.searchVersion());
        result.put("codeRevision", task.codeRevision());
        result.put("inputSha256", task.inputSha256());
        result.put("requestSha256", task.requestSha256());
        if (planSha == null) result.putNull("planSha256"); else result.put("planSha256", planSha);
        result.put("familySize", task.progressTotal());
        result.put("alpha", QuantFactorTaskService.ALPHA);
        result.put("decisionPolicyVersion", QuantFactorTaskService.DECISION_POLICY_VERSION);
        ObjectNode selectionPolicy = result.putObject("selectionPolicy");
        selectionPolicy.put("familySize", task.progressTotal());
        selectionPolicy.put("alpha", QuantFactorTaskService.ALPHA);
        selectionPolicy.put("alphaToken", Double.toHexString(QuantFactorTaskService.ALPHA));
        selectionPolicy.put("decisionPolicyVersion", QuantFactorTaskService.DECISION_POLICY_VERSION);
        selectionPolicy.put("minimumSelectionSamples", QuantFactorTaskService.MIN_SELECTION_SAMPLES);
        selectionPolicy.put("multiplicityMethod", "bonferroni");
        selectionPolicy.put("directionRule", "rank_ic_times_direction_positive");
        selectionPolicy.put("costRule", "cost_adjusted_contribution_positive");
        if (bucketRule != null) selectionPolicy.set("bucketRule", bucketRule);
        ObjectNode counts = result.putObject("counts");
        for (String status : TERMINAL_TRIAL_STATUSES) {
            counts.put(status.toLowerCase(Locale.ROOT),
                    trials.stream().filter(item -> status.equals(item.status())).count());
        }
        var trialArray = result.putArray("trials");
        for (var trial : trials) trialArray.add(service.trialJson(trial));
        result.set("leakageCheck", leakage);
        result.set("unavailable", service.parseOrNull(task.unavailableJson()));
        ObjectNode resultSummary = result.putObject("resultSummary");
        resultSummary.put("schemaVersion", 1);
        resultSummary.put("familySize", task.progressTotal());
        resultSummary.put("alpha", QuantFactorTaskService.ALPHA);
        resultSummary.put("decisionPolicyVersion", QuantFactorTaskService.DECISION_POLICY_VERSION);
        if (bucketRule != null) resultSummary.set("bucketRule", bucketRule);
        else resultSummary.put("bucketRuleVersion", 1);
        resultSummary.put("independentCandidateCount", trials.stream()
                .filter(item -> "CANDIDATE".equals(item.status())).count());
        resultSummary.put("duplicateReuseCount", trials.stream()
                .filter(item -> "DUPLICATE_REUSED".equals(item.status())).count());
        resultSummary.put("allTrialsTerminal", true);
        ArrayNode decisions = mapper.createArrayNode();
        for (var trial : trials) {
            JsonNode evidence = service.parseOrNull(trial.resultJson());
            ObjectNode decision = decisions.addObject();
            decision.put("evaluationKey", trial.evaluationKey());
            decision.put("status", trial.status());
            decision.put("stage", trial.stage());
            decision.put("reason", trial.reason());
            if (evidence.path("adjustedPValue").isNumber()) {
                decision.set("adjustedPValue", evidence.get("adjustedPValue"));
            } else {
                decision.putNull("adjustedPValue");
            }
            if (evidence.has("costAdjustedContribution")) {
                decision.set("costAdjustedContribution", evidence.get("costAdjustedContribution"));
            } else {
                decision.putNull("costAdjustedContribution");
            }
            decision.put("independentHoldout",
                    evidence.path("independentHoldout").isBoolean()
                            && evidence.path("independentHoldout").asBoolean());
        }
        resultSummary.put("decisionSha256", service.canonicalSha(decisions));
        String leakageJson = leakage.isNull() ? task.leakageCheckJson() : service.json(leakage);
        boolean hasScoredOrEliminated = trials.stream().anyMatch(item ->
                Set.of("CANDIDATE", "ELIMINATED", "DUPLICATE_REUSED").contains(item.status()));
        if (!hasScoredOrEliminated) {
            finishClaimed(task, lease, "FAILED", service.json(result), leakageJson, "NO_SCORED_TRIALS",
                    "全部预注册假设均未形成有效计分，详情保留失败、超时或预算耗尽原因。", clock.millis());
            return;
        }
        finishClaimed(task, lease, "COMPLETED", service.json(result), leakageJson, null, null, clock.millis());
    }

    private void finishCancelled(QuantFactorTaskStore.TaskRow task, String lease) {
        long now = clock.millis();
        store.markRemainingTrials(task.id(), lease, task.attempt(), "FAILED", "任务已取消。", now);
        finishClaimed(task, lease, "CANCELLED", null, task.leakageCheckJson(), null, "任务已取消。", now);
    }

    private void finishClaimed(QuantFactorTaskStore.TaskRow task, String lease, String status, String resultJson,
                               String leakageJson, String failureCode, String failureReason, long now) {
        var trials = store.trials(task.id());
        int updated = store.finishTask(task.id(), lease, task.attempt(), status, resultJson, leakageJson,
                failureCode, failureReason, terminalCount(trials), trials.size(), now);
        if (updated != 1) return;
        store.addEvent(task.id(), status, switch (status) {
            case "COMPLETED" -> "因子搜索完成，全部预注册假设均有终态。";
            case "CANCELLED" -> "因子搜索已取消。";
            default -> "因子搜索已结束。";
        }, null, now);
    }

    private void failOrRetry(String taskId, String lease, int claimedAttempt, Exception failure) {
        long now = clock.millis();
        var task = store.findTask(taskId).orElse(null);
        if (task == null || !isLeaseOwner(task, lease, claimedAttempt)) return;
        if (store.heartbeat(taskId, lease, task.attempt(), safeAdd(now, properties.getLeaseMs()), now) != 1) return;
        String code = statusCode(failure);
        String reason = safeMessage(failure, "因子搜索任务执行失败。");
        if (!(failure instanceof NonRetryableFailure) && task.attempt() < task.maxAttempts()
                && !timeout(failure)) {
            if (store.requeueForRetry(taskId, lease, task.attempt(), code, reason, now) == 1) {
                store.addEvent(taskId, "RETRY_QUEUED", "基础设施失败，已保留失败原因并交由下一次租约重试。",
                        json(Map.of("failureCode", code, "failureReason", reason)), now);
                return;
            }
        }
        store.markRemainingTrials(taskId, lease, task.attempt(), "FAILED", reason, now);
        finishClaimed(task, lease, "FAILED", null, task.leakageCheckJson(), code, reason, now);
    }

    private boolean isLeaseOwner(QuantFactorTaskStore.TaskRow task, String lease, int attempt) {
        return lease.equals(task.leaseOwner()) && task.attempt() == attempt && "RUNNING".equals(task.status());
    }

    private static int terminalCount(List<QuantFactorTaskStore.TrialRow> trials) {
        return (int) trials.stream().filter(item -> TERMINAL_TRIAL_STATUSES.contains(item.status())).count();
    }

    private static Set<String> instrumentIds(JsonNode snapshot) {
        Set<String> result = new LinkedHashSet<>();
        for (JsonNode item : snapshot.path("series")) result.add(item.path("instId").asText());
        return result;
    }

    private static Map<String, QuantFactorTaskService.Hypothesis> hypothesesByKey(
            List<QuantFactorTaskService.Hypothesis> hypotheses) {
        Map<String, QuantFactorTaskService.Hypothesis> map = new LinkedHashMap<>();
        for (var item : hypotheses) map.put(item.hypothesisKey(), item);
        return map;
    }

    private static List<QuantFactorTaskStore.TrialRow> groupTrials(
            List<QuantFactorTaskStore.TrialRow> trials, QuantFactorTaskService.Hypothesis hypothesis,
            Map<String, QuantFactorTaskService.Hypothesis> hypotheses) {
        String group = groupKey(hypothesis);
        return trials.stream().filter(trial -> {
            var item = hypotheses.get(trial.hypothesisKey());
            return item != null && group.equals(groupKey(item));
        }).toList();
    }

    private static String groupKey(QuantFactorTaskService.Hypothesis hypothesis) {
        return hypothesis.formulaId() + ":" + hypothesis.formulaVersion() + ":" + hypothesis.lookbackBars()
                + ":" + hypothesis.direction() + ":" + hypothesis.costBps();
    }

    private static Double score(JsonNode trial) {
        if (!trial.isObject()) return null;
        if (trial.path("score").isNumber()) return trial.path("score").asDouble();
        if (trial.path("holdout").path("rankIc").isNumber()) return trial.path("holdout").path("rankIc").asDouble();
        if (trial.path("development").path("rankIc").isNumber()) {
            return trial.path("development").path("rankIc").asDouble();
        }
        return null;
    }

    private static boolean timeout(Throwable failure) {
        if (failure instanceof ResponseStatusException response && response.getStatusCode().value() == 504) return true;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SocketTimeoutException || cause instanceof HttpTimeoutException) return true;
            if (cause.getMessage() != null && cause.getMessage().toLowerCase(Locale.ROOT).contains("timeout")) return true;
        }
        return false;
    }

    private static String statusCode(Exception failure) {
        if (failure instanceof AttemptsExhausted) return "MAX_ATTEMPTS_EXCEEDED";
        if (failure instanceof ResponseStatusException response) return "HTTP_" + response.getStatusCode().value();
        if (failure instanceof NonRetryableFailure) return "INVALID_EVIDENCE_OR_INPUT";
        return "INFRA_FAILURE";
    }

    private static String safeMessage(Throwable failure, String fallback) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) return fallback;
        return message.length() > 500 ? message.substring(0, 500) : message;
    }

    private static long safeAdd(long left, long right) {
        try {
            return Math.addExact(left, Math.max(0, right));
        } catch (ArithmeticException overflow) {
            return Long.MAX_VALUE;
        }
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception failure) {
            return "{}";
        }
    }

    private record OwnedTrial(QuantFactorTaskStore.TrialRow trial, String ownerToken) { }

    private record HoldoutOverlap(String taskId, JsonNode window) { }

    private record EvidenceValidation(Map<String, JsonNode> trials, String error) {
        static EvidenceValidation failed(String error) {
            return new EvidenceValidation(Map.of(), error);
        }
    }

    private static final class LeaseLost extends RuntimeException {
        private LeaseLost() {
            super(null, null, false, false);
        }
    }

    private static class NonRetryableFailure extends RuntimeException {
        private NonRetryableFailure(String message) {
            super(message);
        }
    }

    private static final class AttemptsExhausted extends NonRetryableFailure {
        private AttemptsExhausted(String message) {
            super(message);
        }
    }
}
