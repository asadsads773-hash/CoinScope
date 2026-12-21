package com.stockvision.quant;

import static com.stockvision.quant.AutonomousResearchModels.CALL_BUDGET_VIOLATION;
import static com.stockvision.quant.AutonomousResearchModels.CALL_FAILED;
import static com.stockvision.quant.AutonomousResearchModels.CALL_REJECTED;
import static com.stockvision.quant.AutonomousResearchModels.CALL_RESERVED;
import static com.stockvision.quant.AutonomousResearchModels.CALL_SUCCEEDED;
import static com.stockvision.quant.AutonomousResearchModels.CALL_UNKNOWN;
import static com.stockvision.quant.AutonomousResearchModels.RUN_BUDGET_BLOCKED;
import static com.stockvision.quant.AutonomousResearchModels.RUN_CALLING_AI;
import static com.stockvision.quant.AutonomousResearchModels.RUN_CANDIDATE;
import static com.stockvision.quant.AutonomousResearchModels.RUN_ELIMINATED;
import static com.stockvision.quant.AutonomousResearchModels.RUN_FAILED;
import static com.stockvision.quant.AutonomousResearchModels.RUN_QUEUED;
import static com.stockvision.quant.AutonomousResearchModels.RUN_REJECTED;
import static com.stockvision.quant.AutonomousResearchModels.RUN_RUNNING;
import static com.stockvision.quant.AutonomousResearchModels.RUN_STOPPED;
import static com.stockvision.quant.AutonomousResearchModels.RUN_VALIDATING;
import static com.stockvision.quant.AutonomousResearchModels.TASK_BLOCKED;
import static com.stockvision.quant.AutonomousResearchModels.TASK_ELIMINATED;
import static com.stockvision.quant.AutonomousResearchModels.TASK_FAILED;
import static com.stockvision.quant.AutonomousResearchModels.TASK_NOT_APPLICABLE;
import static com.stockvision.quant.AutonomousResearchModels.TASK_PENDING;
import static com.stockvision.quant.AutonomousResearchModels.TASK_RUNNING;
import static com.stockvision.quant.AutonomousResearchModels.TASK_STOPPED;
import static com.stockvision.quant.AutonomousResearchModels.TASK_SUCCEEDED;
import static com.stockvision.quant.AutonomousResearchModels.terminalRun;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

final class AutonomousResearchService {
    private static final Logger log = LoggerFactory.getLogger(AutonomousResearchService.class);
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,79}");

    private final AutonomousResearchProperties properties;
    private final AutonomousResearchStore store;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final AutonomousResearchPorts.ProposalPort proposalPort;
    private final AutonomousResearchPorts.ValidatorPort validatorPort;
    private final AutonomousResearchPorts.ContextPort contextPort;
    private final AutonomousResearchPorts.ResearchJobPort researchJobPort;
    private final String instanceId;
    private final ScheduledExecutorService leaseRenewer;

    AutonomousResearchService(
            AutonomousResearchProperties properties,
            AutonomousResearchStore store,
            ObjectMapper mapper,
            Clock clock,
            AutonomousResearchPorts.ProposalPort proposalPort,
            AutonomousResearchPorts.ValidatorPort validatorPort,
            AutonomousResearchPorts.ContextPort contextPort,
            AutonomousResearchPorts.ResearchJobPort researchJobPort) {
        this.properties = properties;
        this.store = store;
        this.mapper = mapper;
        this.clock = clock;
        this.proposalPort = proposalPort;
        this.validatorPort = validatorPort;
        this.contextPort = contextPort;
        this.researchJobPort = researchJobPort;
        this.instanceId = UUID.randomUUID().toString();
        this.leaseRenewer = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "coinscope-ai-research-lease");
            thread.setDaemon(true);
            return thread;
        });
    }

    String enqueue(String requestId, String requestedBy) {
        if (!properties.isEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "AI 自主研究未启用。");
        }
        if (requestId == null || !REQUEST_ID.matcher(requestId).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "requestId 格式无效。");
        }
        String actor = requestedBy == null || requestedBy.isBlank() ? "UNKNOWN" : requestedBy;
        Instant now = clock.instant();
        String triggerKey = "manual:" + actor + ":" + requestId;
        Optional<AutonomousResearchModels.Run> existing = store.runByTrigger(triggerKey);
        if (existing.isPresent()) return existing.get().runId();
        String runId = UUID.randomUUID().toString();
        AutonomousResearchModels.Run created = store.createRun(runId, triggerKey, "manual", actor, now);
        if (!created.runId().equals(runId)) return created.runId();
        store.appendEvent(runId, null, "run_enqueued", event("message", "手动研究轮次已入队，等待 Java 调度器处理。"), now);
        return runId;
    }

    String runOnce() {
        if (!properties.isEnabled()) return null;
        Instant now = clock.instant();
        if (properties.isScheduleEnabled()) ensureScheduledRun(now);
        for (AutonomousResearchModels.Run candidate : store.activeRuns(20)) {
            String owner = instanceId + ":" + UUID.randomUUID();
            if (!store.claimRun(candidate.runId(), owner, now,
                    now.plusMillis(properties.getLeaseTimeoutMs()))) continue;
            AtomicBoolean leaseLost = new AtomicBoolean(false);
            long renewEvery = Math.max(1_000, properties.getLeaseTimeoutMs() / 3);
            ScheduledFuture<?> renewal = leaseRenewer.scheduleAtFixedRate(() -> {
                if (!store.renewRunLease(candidate.runId(), owner, clock.instant(),
                        clock.instant().plusMillis(properties.getLeaseTimeoutMs()))) {
                    leaseLost.set(true);
                }
            }, renewEvery, renewEvery, TimeUnit.MILLISECONDS);
            store.bindLeaseOwner(owner);
            try {
                process(candidate.runId(), now);
            } catch (AutonomousResearchStore.LeaseLostException lost) {
                log.info("autonomous research run {} stopped after lease loss", candidate.runId());
                return null;
            } catch (RuntimeException error) {
                if (leaseLost.get()) {
                    log.info("autonomous research run {} lease was superseded", candidate.runId());
                    return null;
                }
                log.warn("autonomous research run {} failed unexpectedly: {}", candidate.runId(),
                        error.getClass().getSimpleName());
                failRun(candidate.runId(), "internal_error", "研究编排内部错误，已停止后续任务。", now);
            } finally {
                renewal.cancel(false);
                store.releaseRunLease(candidate.runId(), owner, clock.instant());
                store.clearLeaseOwner();
            }
            return candidate.runId();
        }
        return null;
    }

    JsonNode status() {
        Instant now = clock.instant();
        LocalDate day = LocalDate.ofInstant(now, ZoneOffset.UTC);
        BigDecimal dailyLimit = BigDecimal.valueOf(properties.getDailyBudgetUsd());
        BigDecimal reservation = BigDecimal.valueOf(properties.getMaxCostPerRunUsd());
        AutonomousResearchModels.BudgetSnapshot budget = store.budget(day, dailyLimit, reservation, now);
        ObjectNode status = mapper.createObjectNode();
        status.put("schemaVersion", "v12.ai-research.status.v1");
        status.put("enabled", properties.isEnabled());
        status.put("scheduleEnabled", properties.isScheduleEnabled());
        status.put("scheduleIntervalMinutes", properties.getScheduleIntervalMinutes());
        status.put("providerConfigured", "ai-gateway".equals(properties.getProposalMode())
                || !properties.getProposalUrl().isBlank());
        status.put("providerMode", properties.getProposalMode());
        status.put("validatorConfigured", configured(properties.getValidatorUrl()));
        status.put("contextConfigured", configured(properties.getContextUrl()));
        status.put("researchJobsConfigured", configured(properties.getResearchJobsUrl()));
        status.put("upstreamConfigured", properties.upstreamConfigured());
        status.put("maxCostPerRunUsd", properties.getMaxCostPerRunUsd());
        List<AutonomousResearchModels.Run> latest = store.runs(1);
        if (latest.isEmpty()) status.putNull("lastRunAt");
        else status.put("lastRunAt", (latest.getFirst().finishedAt() == null
                ? latest.getFirst().createdAt() : latest.getFirst().finishedAt()).toString());
        if (properties.isScheduleEnabled()) {
            status.put("nextRunAt", nextSlot(now).plusSeconds(
                    properties.getScheduleIntervalMinutes() * 60L).toString());
        } else {
            status.putNull("nextRunAt");
        }
        String reason = null;
        if (!properties.isEnabled()) reason = "AI 自主研究未启用。";
        else if (!properties.upstreamConfigured()) reason = "提案、校验、上下文或研究作业上游未配置。";
        else if (budget.blocked()) reason = budget.reason();
        if (reason == null) status.putNull("reason"); else status.put("reason", reason);
        ObjectNode budgetNode = status.putObject("budget");
        number(budgetNode, "dailyLimitUsd", budget.dailyLimitUsd());
        number(budgetNode, "spentTodayUsd", budget.spentTodayUsd());
        number(budgetNode, "remainingUsd", budget.remainingUsd());
        budgetNode.put("blocked", budget.blocked());
        if (budget.reason() == null) budgetNode.putNull("reason"); else budgetNode.put("reason", budget.reason());
        ObjectNode permissions = status.putObject("permissions");
        permissions.put("orders", false);
        permissions.put("live", false);
        permissions.put("strategyActivation", false);
        permissions.put("aiOverride", false);
        permissions.put("riskChanges", false);
        ArrayNode taskTypes = status.putArray("allowedTaskTypes");
        AutonomousResearchPolicy.TASK_TYPES.forEach(taskTypes::add);
        ArrayNode limitations = status.putArray("limitations");
        limitations.add("AI 与 23–27 任务仅生成研究候选或淘汰结论，不授予交易、策略启用或风控修改权限。");
        limitations.add("供应商与服务器真实运行尚未验收；本轮仅使用本地替身验证。");
        limitations.add("关闭 AI 或研究调度不会修改原有订单管理与风险保护路径。");
        return status;
    }

    JsonNode listRuns(int limit) {
        ArrayNode items = mapper.createArrayNode();
        for (AutonomousResearchModels.Run run : store.runs(limit)) {
            items.add(runView(run, false));
        }
        ObjectNode response = mapper.createObjectNode();
        response.put("schemaVersion", "v12.ai-research.run-list.v1");
        response.set("items", items);
        response.put("total", items.size());
        return response;
    }

    JsonNode run(String runId) {
        AutonomousResearchModels.Run run = store.run(runId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "研究轮次不存在。"));
        return runView(run, true);
    }

    private void ensureScheduledRun(Instant now) {
        if (!properties.upstreamConfigured()) return;
        Instant slot = previousSlot(now);
        String triggerKey = "schedule:" + slot.getEpochSecond();
        if (store.runByTrigger(triggerKey).isPresent()) return;
        String runId = UUID.randomUUID().toString();
        store.createRun(runId, triggerKey, "schedule", "SYSTEM", now);
        store.appendEvent(runId, null, "run_scheduled",
                event("message", "服务器调度槽已创建，无需浏览器在线。"), now);
    }

    private void process(String runId, Instant now) {
        AutonomousResearchModels.Run run = store.run(runId).orElseThrow();
        if (terminalRun(run.status())) return;
        boolean proceed = switch (run.status()) {
            case RUN_QUEUED -> advanceQueued(run, now);
            case RUN_CALLING_AI -> recoverUnknownModelCall(run, now);
            case RUN_VALIDATING -> advanceValidation(run, now);
            case RUN_RUNNING -> {
                advanceTasks(run, now);
                yield false;
            }
            default -> false;
        };
        if (!proceed) return;
        run = store.run(runId).orElseThrow();
        if (RUN_VALIDATING.equals(run.status())) {
            if (!advanceValidation(run, now)) return;
            run = store.run(runId).orElseThrow();
        }
        if (RUN_RUNNING.equals(run.status())) advanceTasks(run, now);
    }

    private boolean advanceQueued(AutonomousResearchModels.Run run, Instant now) {
        Optional<AutonomousResearchModels.ModelCall> pending = store.activeReservedCall(run.runId());
        if (pending.isPresent()) {
            store.settleCall(pending.get().callId(), CALL_UNKNOWN, null, null, null, null,
                    pending.get().gatewayRequestId(), "ai_call_outcome_unknown",
                    "重启时模型调用结果未知。", now);
            store.appendEvent(run.runId(), null, "ai_call_outcome_unknown",
                    event("callId", pending.get().callId())
                            .put("message", "重启时发现未结算模型调用，费用记为未知，禁止重放。"), now);
            store.finishRun(run.runId(), RUN_FAILED, "FAILED",
                    "重启时模型调用结果未知，禁止重放，已停止后续任务。", now);
            return false;
        }
        LocalDate day = LocalDate.ofInstant(now, ZoneOffset.UTC);
        BigDecimal dailyLimit = BigDecimal.valueOf(properties.getDailyBudgetUsd());
        BigDecimal reservation = BigDecimal.valueOf(properties.getMaxCostPerRunUsd());
        AutonomousResearchModels.BudgetSnapshot budget = store.budget(day, dailyLimit, reservation, now);
        if (budget.blocked()) {
            store.appendEvent(run.runId(), null, "budget_blocked",
                    event("message", budget.reason()), now);
            store.finishRun(run.runId(), RUN_BUDGET_BLOCKED, "BUDGET_BLOCKED", budget.reason(), now);
            return false;
        }
        AutonomousResearchPorts.ContextResponse context;
        try {
            context = contextPort.read(properties.getMaxContextItems());
        } catch (RuntimeException error) {
            String code = error instanceof AutonomousResearchPorts.PortProtocolException
                    ? "research_context_invalid" : "research_context_unavailable";
            store.appendEvent(run.runId(), null, code,
                    event("message", "授权脱敏研究结果不可用，未调用模型。"), now);
            store.finishRun(run.runId(), RUN_FAILED, "FAILED", "授权脱敏研究结果不可用，未调用模型。", now);
            return false;
        }
        String contextJson = json(context.context());
        store.saveContext(run.runId(), contextJson, context.digest(), now);
        store.appendEvent(run.runId(), null, "context_frozen",
                event("contextDigest", context.digest()).put("items", context.context().path("items").size()), now);

        String callId = UUID.randomUUID().toString();
        String idempotencyKey = "v12-ai-model-" + run.runId();
        ObjectNode requestIdentity = mapper.createObjectNode();
        requestIdentity.put("runId", run.runId());
        requestIdentity.put("contextDigest", context.digest());
        requestIdentity.put("maxCostUsd", reservation);
        ArrayNode allowed = requestIdentity.putArray("allowedTaskTypes");
        AutonomousResearchPolicy.TASK_TYPES.forEach(allowed::add);
        String requestDigest = AutonomousResearchPolicy.sha256(AutonomousResearchPolicy.canonicalJson(requestIdentity));
        AutonomousResearchModels.ModelCall call = new AutonomousResearchModels.ModelCall(
                callId, run.runId(), idempotencyKey, day, null, null, null, requestDigest,
                CALL_RESERVED, reservation, null, null, null, null, now, null);
        AutonomousResearchModels.BudgetSnapshot reservationOutcome =
                store.reserveCall(call, dailyLimit);
        if (reservationOutcome.blocked()) {
            store.appendEvent(run.runId(), null, "budget_blocked",
                    event("message", reservationOutcome.reason()), now);
            store.finishRun(run.runId(), RUN_BUDGET_BLOCKED, "BUDGET_BLOCKED",
                    reservationOutcome.reason(), now);
            return false;
        }
        store.setRunStatus(run.runId(), RUN_CALLING_AI, null, now);
        store.appendEvent(run.runId(), null, "model_call_reserved",
                event("callId", callId).put("reservedCostUsd", reservation), now);

        AutonomousResearchPorts.ProposalResponse response;
        try {
            response = proposalPort.propose(new AutonomousResearchPorts.ProposalRequest(
                    run.runId(), callId, now, context.digest(), context.context(), reservation,
                    AutonomousResearchPolicy.TASK_TYPES));
        } catch (AutonomousResearchPorts.PortBudgetException error) {
            store.settleCall(callId, CALL_REJECTED, null, null, BigDecimal.ZERO, null, null,
                    "ai_gateway_budget_rejected", "AI 网关预算门禁拒绝了模型调用。", now);
            store.appendEvent(run.runId(), null, "ai_gateway_budget_rejected",
                    event("message", "AI 网关预算门禁拒绝了模型调用，未创建研究任务。"), now);
            store.finishRun(run.runId(), RUN_BUDGET_BLOCKED, "BUDGET_BLOCKED",
                    "AI 网关预算门禁拒绝了模型调用，未创建研究任务。", now);
            return false;
        } catch (AutonomousResearchPorts.PortUnavailableException error) {
            store.settleCall(callId, CALL_UNKNOWN, null, null, null, null, null,
                    "ai_proposal_unavailable", "提案上游不可用或响应丢失，费用未知。", now);
            store.appendEvent(run.runId(), null, "ai_proposal_unavailable",
                    event("message", "提案上游不可用或响应丢失，费用记为未知，未重试调用。"), now);
            store.finishRun(run.runId(), RUN_FAILED, "FAILED",
                    "提案上游不可用或响应丢失，费用未知，已停止后续任务。", now);
            return false;
        } catch (AutonomousResearchPorts.PortProtocolException error) {
            store.settleCall(callId, CALL_UNKNOWN, null, null, null, null, null,
                    "ai_proposal_invalid", "提案响应格式无效，费用未知。", now);
            store.appendEvent(run.runId(), null, "ai_proposal_invalid",
                    event("message", "提案响应格式无效，费用记为未知，未创建研究任务。"), now);
            store.finishRun(run.runId(), RUN_FAILED, "FAILED",
                    "提案响应格式无效，费用未知，已停止后续任务。", now);
            return false;
        } catch (RuntimeException error) {
            store.settleCall(callId, CALL_UNKNOWN, null, null, null, null, null,
                    "ai_proposal_error", "提案调用异常，费用未知。", now);
            store.appendEvent(run.runId(), null, "ai_proposal_error",
                    event("message", "提案调用异常，费用记为未知，未创建研究任务。"), now);
            store.finishRun(run.runId(), RUN_FAILED, "FAILED",
                    "提案调用异常，费用未知，已停止后续任务。", now);
            return false;
        }
        JsonNode proposal = response.proposal();
        String provider = firstText(response.provider(), proposal.path("source").path("provider").asText(""), "unattributed");
        String model = firstText(response.model(), proposal.path("source").path("model").asText(""), "unknown");
        BigDecimal actualCost = response.estimatedCostUsd();
        if (actualCost == null) {
            store.settleCall(callId, CALL_UNKNOWN, provider, model, null, jsonOrNull(response.usage()),
                    response.gatewayRequestId(), "ai_cost_unknown", "模型调用费用未知。", now);
            store.appendEvent(run.runId(), null, "ai_cost_unknown",
                    event("message", "模型调用费用未知，已阻断后续任务。"), now);
            store.finishRun(run.runId(), RUN_FAILED, "FAILED",
                    "模型调用费用未知，已阻断后续任务。", now);
            return false;
        }
        if (actualCost.compareTo(reservation) > 0) {
            store.settleCall(callId, CALL_BUDGET_VIOLATION, provider, model, actualCost,
                    jsonOrNull(response.usage()), response.gatewayRequestId(), "ai_budget_violation",
                    "模型调用实际费用超过本轮预留。", now);
            store.appendEvent(run.runId(), null, "budget_violation",
                    event("message", "模型调用实际费用超过本轮预留，未创建研究任务。")
                            .put("actualCostUsd", actualCost).put("reservedCostUsd", reservation), now);
            store.finishRun(run.runId(), RUN_BUDGET_BLOCKED, "BUDGET_BLOCKED",
                    "模型调用实际费用超过本轮预留，未创建研究任务。", now);
            return false;
        }
        store.settleCall(callId, CALL_SUCCEEDED, provider, model, actualCost,
                jsonOrNull(response.usage()), response.gatewayRequestId(), null, null, now);
        String proposalJson = json(proposal);
        store.saveProposal(run.runId(), proposalJson, truncate(proposal.path("proposalId").asText(null), 96),
                null, now);
        store.setRunStatus(run.runId(), RUN_VALIDATING, null, now);
        store.appendEvent(run.runId(), null, "ai_proposal_received",
                event("callId", callId).put("actualCostUsd", actualCost)
                        .put("model", model).put("provider", provider), now);
        return true;
    }

    private boolean recoverUnknownModelCall(AutonomousResearchModels.Run run, Instant now) {
        Optional<AutonomousResearchModels.ModelCall> active = store.activeReservedCall(run.runId());
        if (active.isPresent()) {
            store.settleCall(active.get().callId(), CALL_UNKNOWN, null, null, null, null,
                    active.get().gatewayRequestId(), "ai_call_outcome_unknown",
                    "重启时模型调用结果未知。", now);
            store.appendEvent(run.runId(), null, "ai_call_outcome_unknown",
                    event("callId", active.get().callId())
                            .put("message", "重启时发现未结算模型调用，费用记为未知，禁止重放。"), now);
            store.finishRun(run.runId(), RUN_FAILED, "FAILED",
                    "重启时模型调用结果未知，禁止重放，已停止后续任务。", now);
            return false;
        }
        if (run.proposalJson() != null) {
            store.setRunStatus(run.runId(), RUN_VALIDATING, null, now);
            return true;
        }
        store.finishRun(run.runId(), RUN_FAILED, "FAILED", "模型调用状态不一致，已停止。", now);
        return false;
    }

    private boolean advanceValidation(AutonomousResearchModels.Run run, Instant now) {
        JsonNode raw = parse(run.proposalJson());
        if (raw == null) {
            store.finishRun(run.runId(), RUN_REJECTED, "REJECTED", "缺少结构化提案，拒绝执行。", now);
            return false;
        }
        store.saveRawProposal(run.runId(), json(raw), now);
        AutonomousResearchPorts.ValidationResponse validation;
        try {
            validation = validatorPort.validate(raw);
        } catch (RuntimeException error) {
            String code = error instanceof AutonomousResearchPorts.PortProtocolException
                    ? "proposal_validator_invalid" : "proposal_validator_unavailable";
            store.appendEvent(run.runId(), null, code,
                    event("message", "提案校验器不可用或响应无效，未创建研究任务。"), now);
            store.finishRun(run.runId(), RUN_FAILED, "FAILED",
                    "提案校验器不可用或响应无效，未创建研究任务。", now);
            return false;
        }
        if (!validation.accepted()) {
            store.saveValidation(run.runId(), json(validation.validation()), now);
            String reason = reason(validation.issues(), "提案未通过规则校验。");
            store.appendEvent(run.runId(), null, "proposal_rejected",
                    event("message", reason), now);
            store.finishRun(run.runId(), RUN_REJECTED, "REJECTED", reason, now);
            return false;
        }
        JsonNode normalized = validation.normalizedProposal();
        List<String> javaIssues = new ArrayList<>(AutonomousResearchPolicy.validateNormalizedProposal(normalized));
        String computedHash = AutonomousResearchPolicy.sha256(AutonomousResearchPolicy.canonicalJson(normalized));
        if (!computedHash.equals(validation.proposalHash())) {
            javaIssues.add("proposal_hash_mismatch");
        }
        if (validation.validation() == null
                || !AutonomousResearchPolicy.permissionsAreResearchOnly(
                validation.validation().path("permissions"))) {
            javaIssues.add("validator_permissions_not_research_only");
        }
        ObjectNode storedValidation = validation.validation() == null
                ? mapper.createObjectNode() : validation.validation().deepCopy();
        ArrayNode javaIssueNode = storedValidation.putArray("javaIssues");
        javaIssues.forEach(javaIssueNode::add);
        store.saveValidation(run.runId(), json(storedValidation), now);
        if (!javaIssues.isEmpty()) {
            String reason = reason(javaIssues, "Java 规则复核未通过。");
            store.appendEvent(run.runId(), null, "proposal_rejected",
                    event("message", reason), now);
            store.finishRun(run.runId(), RUN_REJECTED, "REJECTED", reason, now);
            return false;
        }
        store.saveProposal(run.runId(), json(normalized),
                normalized.path("proposalId").asText(), validation.proposalHash(), now);
        List<AutonomousResearchModels.PlanTask> plan = buildPlan(run.runId(), normalized,
                validation.proposalHash(), run.contextDigest());
        List<AutonomousResearchModels.Task> tasks = store.ensurePlan(
                run.runId(), plan, validation.proposalHash(), properties.getMaxAttempts(), now);
        ObjectNode planPayload = event("proposalHash", validation.proposalHash());
        ArrayNode taskNodes = planPayload.putArray("tasks");
        for (AutonomousResearchModels.Task task : tasks) {
            taskNodes.addObject().put("taskId", task.taskId()).put("itemNumber", task.taskType())
                    .put("parentTaskId", task.parentTaskId() == null ? "" : task.parentTaskId());
        }
        store.appendEvent(run.runId(), null, "proposal_validated",
                event("proposalHash", validation.proposalHash()).put("message", "提案通过确定性规则复核。"), now);
        store.appendEvent(run.runId(), null, "task_plan_created", planPayload, now);
        store.setRunStatus(run.runId(), RUN_RUNNING, null, now);
        return true;
    }

    private List<AutonomousResearchModels.PlanTask> buildPlan(
            String runId, JsonNode proposal, String proposalHash, String contextDigest) {
        ObjectNode common = mapper.createObjectNode();
        common.put("proposalId", proposal.path("proposalId").asText());
        common.put("proposalHash", proposalHash);
        common.put("contextDigest", contextDigest);
        common.set("symbols", proposal.path("symbols").deepCopy());
        common.put("timeframe", proposal.path("timeframe").asText());
        common.put("direction", proposal.path("direction").asText());
        common.set("factor", proposal.path("factor").deepCopy());
        common.set("rules", proposal.path("rules").deepCopy());
        common.put("researchOnly", true);
        List<AutonomousResearchModels.PlanTask> tasks = new ArrayList<>();
        for (int index = 0; index < AutonomousResearchPolicy.TASK_TYPES.size(); index++) {
            int type = AutonomousResearchPolicy.TASK_TYPES.get(index);
            String name = AutonomousResearchPolicy.TASK_NAMES.get(index);
            ObjectNode parameters = common.deepCopy();
            parameters.put("taskType", type);
            parameters.put("taskName", name);
            ObjectNode constraints = parameters.putObject("stageConstraints");
            switch (type) {
                case 23 -> {
                    constraints.put("mode", "historical-backtest");
                    constraints.put("costModel", "frozen-research-costs");
                    constraints.put("executionModel", "research-only");
                }
                case 24 -> {
                    constraints.put("mode", "factor-mining");
                    constraints.put("maxCandidates", 8);
                    constraints.put("declaredParametersOnly", true);
                }
                case 25 -> {
                    constraints.put("mode", "multi-factor-fusion");
                    constraints.put("minimumFactors", 2);
                    constraints.put("benchmark", "single-factor-and-matched-exposure");
                }
                case 26 -> {
                    constraints.put("mode", "out-of-sample");
                    constraints.put("minimumFolds", 3);
                }
                case 27 -> {
                    constraints.put("mode", "strategy-competition");
                    constraints.put("capitalUsdt", 10_000);
                    ArrayNode multipliers = constraints.putArray("costStressMultipliers");
                    multipliers.add(1).add(2);
                    constraints.put("allowAllEliminated", true);
                }
                default -> throw new IllegalStateException("unsupported research task type");
            }
            String digest = AutonomousResearchPolicy.sha256(AutonomousResearchPolicy.canonicalJson(parameters));
            ObjectNode enriched = parameters.deepCopy();
            enriched.set("proposal", proposal.deepCopy());
            enriched.set("normalizedProposal", proposal.deepCopy());
            enriched.put("proposalHash", proposalHash);
            if (type != 23) {
                ObjectNode verified = enriched.putObject("verifiedParent");
                verified.put("item", AutonomousResearchPolicy.TASK_TYPES.get(index - 1));
                verified.put("taskId", "");
                verified.put("externalJobId", "");
                verified.put("status", "SUCCEEDED");
                verified.put("conclusion", "CANDIDATE");
                verified.put("outputDigest", "");
            }
            tasks.add(new AutonomousResearchModels.PlanTask(
                    "item-" + type + "-" + name, type, name, json(enriched), digest));
        }
        return tasks;
    }

    private void advanceTasks(AutonomousResearchModels.Run run, Instant now) {
        List<AutonomousResearchModels.Task> tasks = store.tasks(run.runId());
        if (tasks.isEmpty()) {
            failRun(run.runId(), "task_plan_missing", "研究任务计划缺失，已停止。", now);
            return;
        }
        for (int index = 0; index < tasks.size(); index++) {
            AutonomousResearchModels.Task task = store.task(tasks.get(index).taskId()).orElseThrow();
            if (task.terminal()) {
                if (TASK_ELIMINATED.equals(task.status()) || TASK_FAILED.equals(task.status())
                        || TASK_STOPPED.equals(task.status())) {
                    concludeStoppedTask(run, task, now);
                    return;
                }
                continue;
            }
            if (TASK_BLOCKED.equals(task.status())) {
                store.markTaskPending(task.taskId(), now);
                store.appendEvent(run.runId(), task.taskId(), "task_ready",
                        event("message", "依赖已满足，任务进入可提交状态。")
                                .put("itemNumber", task.taskType()), now);
                task = store.task(task.taskId()).orElseThrow();
            }
            if (TASK_PENDING.equals(task.status())) {
                if (task.attempt() >= task.maxAttempts()) {
                    failTask(run, task, "attempt_limit_exhausted", "研究任务重试次数已用尽。", false, now);
                    return;
                }
                store.beginTaskAttempt(task.taskId(),
                        now.plusMillis(properties.getTaskDeadlineMs()), now);
                task = store.task(task.taskId()).orElseThrow();
                AutonomousResearchPorts.JobSnapshot snapshot;
                AutonomousResearchPorts.JobSubmission request;
                try {
                    request = submission(task);
                    store.saveTaskParameters(task.taskId(), json(request.parameters()), now);
                    snapshot = researchJobPort.submit(request);
                } catch (AutonomousResearchPorts.PortProtocolException error) {
                    failTask(run, task, "research_job_invalid_response",
                            "研究作业提交响应无效。", false, now);
                    return;
                } catch (RuntimeException error) {
                    handleSubmitFailure(run, task, now);
                    return;
                }
                store.attachExternalJob(task.taskId(), snapshot.jobId(), request.inputDigest(), now, now);
                task = store.task(task.taskId()).orElseThrow();
                store.appendEvent(run.runId(), task.taskId(), "task_submitted",
                        event("externalJobId", snapshot.jobId()).put("attempt", task.attempt())
                                .put("itemNumber", task.taskType()), now);
                if (!snapshot.terminal()) return;
                if (!handleSnapshot(run, task, snapshot, now)) return;
                continue;
            }
            if (TASK_RUNNING.equals(task.status())) {
                if (task.nextPollAt() != null && task.nextPollAt().isAfter(now)) return;
                if (task.deadlineAt() != null && !now.isBefore(task.deadlineAt())) {
                    failTask(run, task, "task_deadline_exceeded",
                            "研究任务超过截止时间，未继续轮询或恢复。", false, now);
                    return;
                }
                AutonomousResearchPorts.JobSnapshot snapshot;
                if (task.externalJobId() == null || task.externalJobId().isBlank()) {
                    if (task.attempt() >= task.maxAttempts()) {
                        failTask(run, task, "submit_outcome_unknown",
                                "任务提交结果未知且重试次数已用尽。", false, now);
                        return;
                    }
                    store.beginTaskAttempt(task.taskId(),
                            now.plusMillis(properties.getTaskDeadlineMs()), now);
                    task = store.task(task.taskId()).orElseThrow();
                    AutonomousResearchPorts.JobSubmission request;
                    try {
                        request = submission(task);
                        store.saveTaskParameters(task.taskId(), json(request.parameters()), now);
                        snapshot = researchJobPort.submit(request);
                    } catch (RuntimeException error) {
                        handleSubmitFailure(run, task, now);
                        return;
                    }
                    store.attachExternalJob(task.taskId(), snapshot.jobId(), request.inputDigest(), now, now);
                    task = store.task(task.taskId()).orElseThrow();
                    store.appendEvent(run.runId(), task.taskId(), "task_reconciled",
                            event("externalJobId", snapshot.jobId()).put("attempt", task.attempt()), now);
                } else {
                    try {
                        snapshot = researchJobPort.status(task.externalJobId(), task.idempotencyKey());
                    } catch (AutonomousResearchPorts.PortProtocolException error) {
                        failTask(run, task, "research_job_status_invalid",
                                "研究作业状态响应无效。", false, now);
                        return;
                    } catch (RuntimeException error) {
                        long backoffMs = pollBackoffMs(task.attempt());
                        Instant nextPollAt = now.plusMillis(backoffMs);
                        store.scheduleTaskPoll(task.taskId(), nextPollAt,
                                Math.toIntExact(backoffMs / 1000L),
                                "research_job_poll_unavailable",
                                "研究作业状态暂不可用，保留任务编号等待恢复。", now);
                        store.appendEvent(run.runId(), task.taskId(), "task_poll_unavailable",
                                event("message", "研究作业状态暂不可用，保留任务编号等待恢复。")
                                        .put("externalJobId", task.externalJobId())
                                        .put("nextPollAt", nextPollAt.toString())
                                        .put("backoffMs", backoffMs), now);
                        return;
                    }
                }
                if (!snapshot.terminal()) return;
                if (!handleSnapshot(run, task, snapshot, now)) return;
            }
        }
        tasks = store.tasks(run.runId());
        AutonomousResearchModels.Task last = tasks.getLast();
        if (TASK_SUCCEEDED.equals(last.status()) && "CANDIDATE".equals(last.conclusion())) {
            String reason = parse(last.outcomeJson()) == null ? null
                    : parse(last.outcomeJson()).path("reason").asText(null);
            String summary = reason == null || reason.isBlank()
                    ? "研究候选，仅保留研究结论，不授予交易、策略启用或风控权限。"
                    : "研究候选：" + reason;
            store.appendEvent(run.runId(), last.taskId(), "run_concluded",
                    event("outcome", "CANDIDATE").put("message", summary), now);
            store.finishRun(run.runId(), RUN_CANDIDATE, "CANDIDATE", summary, now);
        } else {
            store.stopFollowingTasks(run.runId(), last.stageOrder(), now);
            store.appendEvent(run.runId(), last.taskId(), "run_concluded",
                    event("outcome", "ELIMINATED")
                            .put("message", "最终任务未形成候选，保留淘汰结论。"), now);
            store.finishRun(run.runId(), RUN_ELIMINATED, "ELIMINATED",
                    "最终任务未形成候选，保留淘汰结论。", now);
        }
    }

    private boolean handleSnapshot(
            AutonomousResearchModels.Run run, AutonomousResearchModels.Task task,
            AutonomousResearchPorts.JobSnapshot snapshot, Instant now) {
        if (snapshot.succeeded()) {
            JsonNode result = snapshot.result();
            try {
                if (result == null) throw new IllegalArgumentException("result is missing");
                boolean admitted = result.path("admitted").booleanValue();
                String conclusion = result.path("conclusion").asText("");
                boolean optional = task.taskType() == 24 || task.taskType() == 25;
                if ("NOT_APPLICABLE".equals(conclusion) && !optional) {
                    throw new IllegalArgumentException("required task cannot be not applicable");
                }
                if ("CANDIDATE".equals(conclusion) != admitted) {
                    throw new IllegalArgumentException("admitted flag conflicts with conclusion");
                }
                String status = switch (conclusion) {
                    case "CANDIDATE" -> TASK_SUCCEEDED;
                    case "NOT_APPLICABLE" -> TASK_NOT_APPLICABLE;
                    default -> TASK_ELIMINATED;
                };
                String admission = switch (conclusion) {
                    case "CANDIDATE" -> "admitted";
                    case "NOT_APPLICABLE" -> "not_applicable";
                    case "INCONCLUSIVE" -> "inconclusive";
                    default -> "rejected";
                };
                BigDecimal resources = decimalResource(result, "computeUnits");
                BigDecimal cost = decimalResource(result, "estimatedCostUsd");
                store.finishTask(task.taskId(), status, admission, conclusion, json(result),
                        resources, cost, null, null, false, now);
                ObjectNode payload = event("outcome", conclusion).put("itemNumber", task.taskType());
                if (resources != null) payload.put("resourceUnits", resources);
                if (cost != null) payload.put("costUsd", cost);
                String reason = result.path("reason").asText("");
                if (!reason.isBlank()) payload.put("message", reason);
                store.appendEvent(run.runId(), task.taskId(),
                        TASK_ELIMINATED.equals(status) ? "task_eliminated" : "task_completed", payload, now);
                if (TASK_ELIMINATED.equals(status)) {
                    store.stopFollowingTasks(run.runId(), task.stageOrder(), now);
                    String message = "任务 " + task.taskType() + " 淘汰：" + (reason.isBlank() ? conclusion : reason);
                    store.finishRun(run.runId(), RUN_ELIMINATED, conclusion, message, now);
                    return false;
                }
                return true;
            } catch (IllegalArgumentException error) {
                failTask(run, task, "research_result_inconsistent", error.getMessage(), false, now);
                return false;
            }
        }
        String code = snapshot.failureCode() == null || snapshot.failureCode().isBlank()
                ? ("cancelled".equals(snapshot.state()) ? "research_job_cancelled" : "research_job_failed")
                : snapshot.failureCode();
        String message = snapshot.failureMessage() == null || snapshot.failureMessage().isBlank()
                ? "研究作业未成功完成。" : snapshot.failureMessage();
        if (snapshot.retryable() && task.attempt() < task.maxAttempts()) {
            store.noteTaskRetry(task.taskId(), code, message, now);
            store.appendEvent(run.runId(), task.taskId(), "task_retry_scheduled",
                    event("message", message).put("failureCode", code).put("attempt", task.attempt())
                            .put("itemNumber", task.taskType()), now);
            return false;
        }
        failTask(run, task, code, message, snapshot.retryable(), now);
        return false;
    }

    private void handleSubmitFailure(
            AutonomousResearchModels.Run run, AutonomousResearchModels.Task task, Instant now) {
        String code = "research_job_submit_unavailable";
        String message = "研究作业端口暂不可用；同一幂等键将在后续调度重试。";
        if (task.attempt() < task.maxAttempts()) {
            store.retryTask(task.taskId(), code, message, now);
            store.appendEvent(run.runId(), task.taskId(), "task_retry_scheduled",
                    event("message", message).put("failureCode", code).put("attempt", task.attempt()), now);
            return;
        }
        failTask(run, task, code, message, true, now);
    }

    private void failTask(AutonomousResearchModels.Run run, AutonomousResearchModels.Task task,
                          String code, String message, boolean retryable, Instant now) {
        store.finishTask(task.taskId(), TASK_FAILED, "failed", "FAILED", null,
                null, null, code, message, retryable, now);
        store.stopFollowingTasks(run.runId(), task.stageOrder(), now);
        store.appendEvent(run.runId(), task.taskId(), "task_failed",
                event("message", message).put("failureCode", code).put("itemNumber", task.taskType()), now);
        store.finishRun(run.runId(), RUN_FAILED, "FAILED",
                "任务 " + task.taskType() + " 失败：" + message + "；后续任务已停止。", now);
    }

    private void concludeStoppedTask(AutonomousResearchModels.Run run,
                                     AutonomousResearchModels.Task task, Instant now) {
        if (TASK_FAILED.equals(task.status())) {
            store.stopFollowingTasks(run.runId(), task.stageOrder(), now);
            String message = task.failureMessage() == null ? "研究任务失败。" : task.failureMessage();
            store.finishRun(run.runId(), RUN_FAILED, "FAILED",
                    "任务 " + task.taskType() + " 失败：" + message + "；后续任务已停止。", now);
        } else if (TASK_ELIMINATED.equals(task.status())) {
            store.stopFollowingTasks(run.runId(), task.stageOrder(), now);
            String message = task.failureMessage() == null ? "研究结论未准入。" : task.failureMessage();
            store.finishRun(run.runId(), RUN_ELIMINATED, task.conclusion() == null ? "ELIMINATED" : task.conclusion(),
                    "任务 " + task.taskType() + " 淘汰：" + message, now);
        } else {
            store.finishRun(run.runId(), RUN_STOPPED, "STOPPED", "后续任务因前序状态停止。", now);
        }
    }

    private void failRun(String runId, String code, String reason, Instant now) {
        store.appendEvent(runId, null, "run_failed",
                event("message", reason).put("failureCode", code), now);
        store.finishRun(runId, RUN_FAILED, "FAILED", reason, now);
    }

    private long pollBackoffMs(int attempt) {
        long base = Math.max(1_000L, properties.getPollDelayMs());
        int shift = Math.min(10, Math.max(0, attempt - 1));
        long value;
        try {
            value = Math.multiplyExact(base, 1L << shift);
        } catch (ArithmeticException overflow) {
            value = Long.MAX_VALUE;
        }
        return Math.min(properties.getMaxPollBackoffMs(), value);
    }

    private AutonomousResearchPorts.JobSubmission submission(AutonomousResearchModels.Task task) {
        JsonNode parameters = parse(task.parametersJson());
        if (parameters == null || !parameters.isObject()) {
            throw new AutonomousResearchPorts.PortProtocolException("task parameters are missing");
        }
        AutonomousResearchModels.Run run = store.run(task.runId())
                .orElseThrow(() -> new IllegalStateException("research run is missing"));
        ObjectNode enriched = ((ObjectNode) parameters).deepCopy();
        JsonNode normalized = parse(run.proposalJson());
        JsonNode raw = parse(run.rawProposalJson());
        if (normalized == null || raw == null || run.proposalHash() == null) {
            throw new AutonomousResearchPorts.PortProtocolException(
                    "raw or normalized proposal evidence is missing");
        }
        enriched.set("proposal", raw.deepCopy());
        enriched.set("normalizedProposal", normalized.deepCopy());
        enriched.put("proposalHash", run.proposalHash());
        String parentExternalJobId = null;
        if (task.parentTaskId() != null) {
            AutonomousResearchModels.Task parent = store.task(task.parentTaskId())
                    .orElseThrow(() -> new IllegalStateException("parent research task is missing"));
            parentExternalJobId = parent.externalJobId();
            JsonNode outcome = parse(parent.outcomeJson());
            String digest = outcome == null ? "" : outcome.path("outputDigest").asText("");
            if (!AutonomousResearchPolicy.validHash(digest) && outcome != null) {
                digest = AutonomousResearchPolicy.sha256(
                        AutonomousResearchPolicy.canonicalJson(outcome));
            }
            if (parentExternalJobId == null || parentExternalJobId.isBlank()
                    || !AutonomousResearchPolicy.validHash(digest)
                    || !(TASK_SUCCEEDED.equals(parent.status())
                    || TASK_NOT_APPLICABLE.equals(parent.status()))) {
                throw new AutonomousResearchPorts.PortProtocolException(
                        "verified parent evidence is incomplete");
            }
            ObjectNode verified = enriched.putObject("verifiedParent");
            verified.put("item", parent.taskType());
            verified.put("taskId", parent.taskId());
            verified.put("externalJobId", parentExternalJobId);
            verified.put("status", parent.status());
            verified.put("conclusion", parent.conclusion());
            verified.put("outputDigest", digest);
        }
        ObjectNode stageInput = AutonomousResearchStageInput.build(
                task.taskId(), task.runId(), task.taskType(), task.taskKey(),
                task.idempotencyKey(), parentExternalJobId, enriched);
        String inputDigest = AutonomousResearchPolicy.sha256(
                AutonomousResearchPolicy.canonicalJson(stageInput));
        return new AutonomousResearchPorts.JobSubmission(
                task.taskId(), task.runId(), task.taskType(), task.taskName(), task.taskKey(),
                task.idempotencyKey(), parentExternalJobId, inputDigest, enriched);
    }

    private JsonNode runView(AutonomousResearchModels.Run run, boolean detail) {
        List<AutonomousResearchModels.Task> tasks = store.tasks(run.runId());
        List<AutonomousResearchModels.ModelCall> calls = store.calls(run.runId());
        List<AutonomousResearchModels.Event> events = store.events(run.runId());
        ObjectNode view = mapper.createObjectNode();
        view.put("runId", run.runId());
        view.put("rootTaskId", tasks.isEmpty() ? null : tasks.getFirst().taskId());
        view.putNull("parentTaskId");
        view.put("requestId", truncate(run.triggerKey(), 128));
        view.put("triggerType", run.triggerType());
        view.put("requestedBy", run.requestedBy());
        view.put("status", run.status());
        view.put("createdAt", run.createdAt().toString());
        if (run.startedAt() == null) view.putNull("startedAt"); else view.put("startedAt", run.startedAt().toString());
        if (run.finishedAt() == null) view.putNull("completedAt"); else view.put("completedAt", run.finishedAt().toString());
        view.put("updatedAt", run.updatedAt().toString());
        if (run.proposalHash() == null) view.putNull("proposalHash"); else view.put("proposalHash", run.proposalHash());

        JsonNode proposal = parse(run.proposalJson());
        JsonNode validation = parse(run.validationJson());
        if (proposal == null) {
            ObjectNode proposalView = view.putObject("proposal");
            proposalView.putNull("proposalId");
            proposalView.putNull("proposalHash");
            proposalView.putNull("title");
            proposalView.putNull("hypothesis");
            proposalView.putNull("mechanism");
            proposalView.putNull("timeframe");
            proposalView.putNull("direction");
            proposalView.putArray("symbols");
            proposalView.put("ruleStatus", "PENDING");
            proposalView.putArray("rejectionReasons");
        } else {
            ObjectNode proposalView = view.putObject("proposal");
            copyText(proposalView, "proposalId", proposal, "proposalId");
            copyText(proposalView, "proposalHash", proposal, "proposalHash");
            proposalView.put("proposalHash", run.proposalHash());
            copyText(proposalView, "title", proposal, "title");
            copyText(proposalView, "hypothesis", proposal, "hypothesis");
            copyText(proposalView, "mechanism", proposal, "mechanism");
            copyText(proposalView, "timeframe", proposal, "timeframe");
            copyText(proposalView, "direction", proposal, "direction");
            if (proposal.path("symbols").isArray()) proposalView.set("symbols", proposal.path("symbols").deepCopy());
            JsonNode source = proposal.path("source");
            if (source.isObject()) {
                ObjectNode sourceView = proposalView.putObject("source");
                copyText(sourceView, "provider", source, "provider");
                copyText(sourceView, "model", source, "model");
            }
            proposalView.put("ruleStatus", validation == null ? "pending"
                    : validation.path("ruleCheck").path("status").asText("failed"));
            if (detail) {
                JsonNode rawProposal = parse(run.rawProposalJson());
                if (rawProposal != null) proposalView.set("rawProposal", rawProposal.deepCopy());
                proposalView.set("normalizedProposal", proposal.deepCopy());
            }
            ArrayNode rejectionReasons = proposalView.putArray("rejectionReasons");
            if (validation != null) {
                addTexts(rejectionReasons, validation.path("issues"));
                addTexts(rejectionReasons, validation.path("javaIssues"));
                if (RUN_REJECTED.equals(run.status()) && rejectionReasons.isEmpty() && run.reason() != null) {
                    rejectionReasons.add(run.reason());
                }
            }
        }
        if (validation != null && validation.path("ruleCheck").isObject()) {
            view.set("ruleCheck", validation.path("ruleCheck").deepCopy());
        } else {
            view.putNull("ruleCheck");
        }

        ArrayNode taskNodes = view.putArray("tasks");
        for (AutonomousResearchModels.Task task : tasks) {
            ObjectNode node = taskNodes.addObject();
            node.put("taskId", task.taskId());
            if (task.parentTaskId() == null) node.putNull("parentTaskId"); else node.put("parentTaskId", task.parentTaskId());
            node.put("rootTaskId", task.rootTaskId());
            node.put("itemNumber", task.taskType());
            node.put("taskNumber", task.taskType());
            node.put("taskType", task.taskName());
            node.put("taskName", task.taskName());
            node.put("taskKey", task.taskKey());
            node.put("idempotencyKey", task.idempotencyKey());
            node.put("status", task.status());
            node.set("dependsOn", parseArray(task.dependsOnJson()));
            node.put("inputDigest", task.inputDigest());
            if (task.externalJobId() == null) node.putNull("externalJobId"); else node.put("externalJobId", task.externalJobId());
            node.put("attempt", task.attempt());
            node.put("maxAttempts", task.maxAttempts());
            number(node, "resourceUnits", task.resourceUnits());
            number(node, "costUsd", task.estimatedCostUsd());
            if (task.failureMessage() == null) {
                if (task.failureCode() == null) node.putNull("failureReason"); else node.put("failureReason", task.failureCode());
            } else node.put("failureReason", task.failureMessage());
            if (task.failureCode() == null) node.putNull("failureCode");
            else node.put("failureCode", task.failureCode());
            if (task.failureMessage() == null) node.putNull("failureMessage");
            else node.put("failureMessage", task.failureMessage());
            if (TASK_ELIMINATED.equals(task.status())) {
                node.put("eliminationReason", task.failureMessage() == null
                        ? task.conclusion() == null ? "未准入" : task.conclusion() : task.failureMessage());
            } else node.putNull("eliminationReason");
            if (task.conclusion() == null) node.putNull("candidateConclusion"); else node.put("candidateConclusion", task.conclusion());
            if (task.admission() == null) {
                node.putNull("admission");
            } else {
                ObjectNode admission = node.putObject("admission");
                admission.put("status", task.admission());
                boolean allowed = "admitted".equals(task.admission());
                admission.put("allowed", allowed);
                ArrayNode admissionReasons = admission.putArray("reasons");
                if (!allowed) {
                    if (task.failureMessage() != null) admissionReasons.add(task.failureMessage());
                    else if (task.conclusion() != null) admissionReasons.add(task.conclusion());
                }
                admission.put("summary", allowed ? "通过当前阶段准入条件。" : "未通过当前阶段准入条件。");
            }
            if (task.startedAt() == null) node.putNull("startedAt"); else node.put("startedAt", task.startedAt().toString());
            if (task.finishedAt() == null) node.putNull("completedAt"); else node.put("completedAt", task.finishedAt().toString());
            if (task.nextPollAt() == null) node.putNull("nextPollAt");
            else node.put("nextPollAt", task.nextPollAt().toString());
            if (task.deadlineAt() == null) node.putNull("deadlineAt");
            else node.put("deadlineAt", task.deadlineAt().toString());
            if (detail) {
                JsonNode parameters = parse(task.parametersJson());
                if (parameters == null) node.putNull("parameters"); else node.set("parameters", parameters);
                JsonNode outcome = parse(task.outcomeJson());
                if (outcome == null) node.putNull("outcome"); else node.set("outcome", outcome);
            }
        }

        ArrayNode callNodes = view.putArray("modelCalls");
        for (AutonomousResearchModels.ModelCall call : calls) {
            ObjectNode node = callNodes.addObject();
            node.put("callId", call.callId());
            node.put("idempotencyKey", call.idempotencyKey());
            if (call.gatewayRequestId() == null) node.putNull("gatewayRequestId");
            else node.put("gatewayRequestId", call.gatewayRequestId());
            node.put("status", call.status());
            if (call.provider() == null) node.putNull("provider"); else node.put("provider", call.provider());
            if (call.model() == null) node.putNull("model"); else node.put("model", call.model());
            node.put("requestDigest", call.requestDigest());
            number(node, "reservedCostUsd", call.reservedCostUsd());
            number(node, "actualCostUsd", call.actualCostUsd());
            node.put("costKnown", call.actualCostUsd() != null);
            JsonNode usage = parse(call.usageJson());
            if (usage == null) node.putNull("usage"); else node.set("usage", usage);
            node.put("startedAt", call.startedAt().toString());
            if (call.finishedAt() == null) node.putNull("finishedAt"); else node.put("finishedAt", call.finishedAt().toString());
            if (call.failureCode() == null) node.putNull("failureCode"); else node.put("failureCode", call.failureCode());
            if (call.failureMessage() == null) node.putNull("failureMessage"); else node.put("failureMessage", call.failureMessage());
        }

        ArrayNode eventNodes = view.putArray("events");
        if (detail) {
            for (AutonomousResearchModels.Event event : events) {
                ObjectNode node = eventNodes.addObject();
                node.put("sequence", event.sequence());
                node.put("at", event.createdAt().toString());
                node.put("type", event.eventType());
                if (event.taskId() == null) node.putNull("taskId"); else node.put("taskId", event.taskId());
                JsonNode payload = parse(event.payloadJson());
                if (payload == null) payload = mapper.createObjectNode();
                node.set("payload", payload);
                node.put("message", payload.path("message").asText(payload.path("outcome").asText("")));
            }
        }

        ObjectNode decision = view.putObject("decision");
        String outcome = run.conclusion() == null ? run.status() : run.conclusion();
        decision.put("outcome", outcome);
        ArrayNode reasons = decision.putArray("reasons");
        if (run.reason() != null && !run.reason().isBlank()) reasons.add(run.reason());
        decision.put("summary", switch (outcome) {
            case "CANDIDATE" -> "研究候选；不授予交易、策略启用或风控修改权限。";
            case "ELIMINATED" -> "研究淘汰；后续任务按准入条件停止。";
            case "REJECTED" -> "提案被规则拒绝；未创建研究任务。";
            case "BUDGET_BLOCKED" -> "预算门禁阻断；未创建或继续研究任务。";
            case "FAILED" -> "研究执行失败；后续任务已停止。";
            default -> "研究轮次尚未形成最终结论。";
        });
        ObjectNode budget = view.putObject("budget");
        BigDecimal reserved = BigDecimal.ZERO;
        BigDecimal actual = BigDecimal.ZERO;
        boolean costKnown = true;
        boolean blocked = RUN_BUDGET_BLOCKED.equals(run.status());
        for (AutonomousResearchModels.ModelCall call : calls) {
            if (call.reservedCostUsd() != null) reserved = reserved.add(call.reservedCostUsd());
            if (call.actualCostUsd() == null) costKnown = false;
            else actual = actual.add(call.actualCostUsd());
            if (CALL_UNKNOWN.equals(call.status()) || CALL_BUDGET_VIOLATION.equals(call.status())) blocked = true;
        }
        number(budget, "reservedUsd", reserved);
        number(budget, "actualCostUsd", costKnown ? actual : null);
        budget.put("costKnown", costKnown);
        budget.put("blocked", blocked);
        if (calls.isEmpty()) budget.putNull("modelCallId");
        else budget.put("modelCallId", calls.getFirst().callId());
        return view;
    }

    private Instant previousSlot(Instant now) {
        long seconds = properties.getScheduleIntervalMinutes() * 60L;
        return Instant.ofEpochSecond((now.getEpochSecond() / seconds) * seconds);
    }

    private Instant nextSlot(Instant now) {
        long seconds = properties.getScheduleIntervalMinutes() * 60L;
        return Instant.ofEpochSecond((now.getEpochSecond() / seconds) * seconds);
    }

    private ObjectNode event(String key, String value) {
        return mapper.createObjectNode().put(key, value);
    }

    private JsonNode parse(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return mapper.readTree(value);
        } catch (JsonProcessingException error) {
            return null;
        }
    }

    private ArrayNode parseArray(String value) {
        JsonNode parsed = parse(value);
        return parsed != null && parsed.isArray() ? (ArrayNode) parsed : mapper.createArrayNode();
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("cannot serialize autonomous research state", error);
        }
    }

    private String jsonOrNull(JsonNode value) {
        return value == null || value.isNull() ? null : json(value);
    }

    private static void number(ObjectNode node, String field, BigDecimal value) {
        if (value == null) node.putNull(field); else node.put(field, value);
    }

    private static String reason(List<String> issues, String fallback) {
        if (issues == null || issues.isEmpty()) return fallback;
        String value = String.join("; ", issues.stream().distinct().toList());
        return truncate(value, 500);
    }

    private static String firstText(String first, String second, String fallback) {
        if (first != null && !first.isBlank()) return first;
        if (second != null && !second.isBlank()) return second;
        return fallback;
    }

    private static String configured(String value) {
        return value != null && !value.isBlank() ? value : null;
    }

    private static void copyText(ObjectNode target, String field, JsonNode source, String sourceField) {
        JsonNode value = source.get(sourceField);
        if (value == null || !value.isTextual()) target.putNull(field); else target.put(field, value.textValue());
    }

    private static void addTexts(ArrayNode target, JsonNode source) {
        if (source != null && source.isArray()) {
            for (JsonNode item : source) if (item.isTextual()) target.add(item.textValue());
        }
    }

    private static BigDecimal decimalResource(JsonNode result, String field) {
        JsonNode value = result.path("resources").get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isNumber() || !Double.isFinite(value.asDouble()) || value.asDouble() < 0) {
            throw new IllegalArgumentException("invalid research resource " + field);
        }
        return value.decimalValue();
    }

    private static String truncate(String value, int maximum) {
        if (value == null) return null;
        return value.length() <= maximum ? value : value.substring(0, maximum);
    }
}
