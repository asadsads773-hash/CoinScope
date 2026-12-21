package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * Item-28 Java control plane. It only writes immutable strategy metadata, lifecycle
 * transitions and audit records; it has no trading gateway or credential dependency.
 */
class QuantStrategyLifecycleService implements QuantStrategyLifecycleAdmission {
    static final String EVENT_CREATED = "VERSION_CREATED";
    static final String EVENT_TRANSITIONED = "STATE_TRANSITIONED";
    static final String EVENT_BUDGET_RENEWED = "RESEARCH_BUDGET_RENEWED";
    private static final Set<String> CREATE_FIELDS = Set.of(
            "requestId", "strategyKey", "displayName", "templateId", "instId", "bar",
            "parameters", "admissionCriteria", "evidenceTaskId", "researchBudgetEndsAt");
    private static final Set<String> PREVIEW_FIELDS = Set.of(
            "expectedRevision", "targetState", "reason", "evidenceTaskId", "evidenceIds",
            "manualReview", "evidence");
    private static final Set<String> CONFIRM_FIELDS = Set.of(
            "requestId", "previewId", "expectedRevision", "targetState", "reason",
            "evidenceTaskId", "evidenceIds", "manualReview", "evidence");
    private static final Set<String> EVIDENCE_BIND_FIELDS = Set.of(
            "kind", "sourceType", "sourceId", "sourceVersion", "accountId", "sessionId");
    private static final Set<String> RENEWAL_FIELDS = Set.of(
            "requestId", "expectedRevision", "newPeriodEndsAt", "reason", "evidenceTaskId");

    private final QuantStrategyLifecycleRepository repository;
    private final ObjectMapper mapper;
    private final QuantStrategyLifecycleProperties properties;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final ObjectProvider<QuantStrategyForwardEvidenceSource> forwardValidation;
    private final ObjectProvider<QuantResearchJobRepository> researchJobs;
    private final ObjectProvider<QuantOutOfSampleRepository> outOfSample;

    QuantStrategyLifecycleService(
            QuantStrategyLifecycleRepository repository,
            ObjectMapper mapper,
            QuantStrategyLifecycleProperties properties,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this(repository, mapper, properties, transactionManager, clock, null, null, null);
    }

    QuantStrategyLifecycleService(
            QuantStrategyLifecycleRepository repository,
            ObjectMapper mapper,
            QuantStrategyLifecycleProperties properties,
            PlatformTransactionManager transactionManager,
            Clock clock,
            ObjectProvider<QuantStrategyForwardEvidenceSource> forwardValidation,
            ObjectProvider<QuantResearchJobRepository> researchJobs,
            ObjectProvider<QuantOutOfSampleRepository> outOfSample) {
        this.repository = repository;
        this.mapper = mapper;
        this.properties = properties;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
        this.forwardValidation = forwardValidation;
        this.researchJobs = researchJobs;
        this.outOfSample = outOfSample;
    }

    JsonNode list(String strategyKey, int limit) {
        if (limit < 1 || limit > properties.getMaxVersions()) {
            throw bad("limit 必须在 1 至 " + properties.getMaxVersions() + " 之间。");
        }
        ObjectNode response = envelope(true);
        ArrayNode versions = response.putArray("versions");
        for (QuantStrategyLifecycleRepository.VersionRow version
                : repository.versions(strategyKey, limit)) {
            versions.add(summary(version));
        }
        response.put("total", versions.size())
                .put("filterStrategyKey", strategyKey == null ? "" : strategyKey.trim());
        return response;
    }

    JsonNode detail(String versionId) {
        VerifiedVersion verified = verifiedVersion(versionId);
        QuantStrategyLifecycleRepository.LifecycleRow lifecycle = requiredLifecycle(versionId);
        ObjectNode response = envelope(true);
        response.set("version", versionJson(verified));
        response.set("lifecycle", lifecycleJson(verified, lifecycle));
        ArrayNode events = response.putArray("events");
        for (QuantStrategyLifecycleRepository.EventRow event : repository.events(versionId)) {
            events.add(eventJson(event));
        }
        ArrayNode renewals = response.putArray("budgetRenewals");
        for (QuantStrategyLifecycleRepository.RenewalRow renewal : repository.renewals(versionId)) {
            renewals.add(renewalJson(renewal));
        }
        ArrayNode evidence = response.putArray("evidence");
        for (QuantStrategyLifecycleRepository.EvidenceRow row : repository.evidenceForVersion(versionId)) {
            evidence.add(evidenceJson(row));
        }
        ArrayNode reviews = response.putArray("manualReviews");
        for (QuantStrategyLifecycleRepository.ManualReviewRow row : repository.manualReviews(versionId)) {
            reviews.add(manualReviewJson(row));
        }
        ArrayNode boundaries = response.putArray("riskBoundaries");
        for (QuantStrategyLifecycleRepository.BoundaryRow row : repository.boundaries(versionId)) {
            boundaries.add(boundaryJson(row));
        }
        ArrayNode bindings = response.putArray("sessionBindings");
        for (QuantStrategyLifecycleRepository.BindingRow row : repository.bindings(versionId)) {
            bindings.add(bindingJson(row));
        }
        response.put("boundSessionCount", repository.bindings(versionId).size());
        response.put("lifecycleEvidenceVersion", 2)
                .put("machineEvidenceRequired", true)
                .put("manualReviewSeparate", true);
        response.set("operationBoundary", boundary());
        return response;
    }

    JsonNode createVersion(JsonNode input, String actor) {
        requireEnabled();
        requireFields(input, CREATE_FIELDS, "策略版本");
        String actorValue = actor(actor);
        String requestId = requestId(input, "requestId");
        String strategyKey = text(input, "strategyKey", 2, 120);
        if (!strategyKey.matches("[A-Za-z0-9][A-Za-z0-9._:-]{1,119}")) {
            throw bad("strategyKey 仅支持字母、数字和 . _ : -，长度 2 至 120。");
        }
        String displayName = text(input, "displayName", 1, 160);
        String templateId = text(input, "templateId", 1, 40);
        String instId = text(input, "instId", 5, 64);
        if (!QuantInstruments.swap(instId)) {
            throw bad("instId 必须是有效的 OKX USDT 永续合约。");
        }
        String bar = text(input, "bar", 2, 8);
        if (!QuantBacktestRequest.supports(templateId, bar)) {
            throw bad("所选策略模板不支持该行情周期。");
        }
        ObjectNode parameters = normalizedParameters(input.get("parameters"), templateId, instId, bar);
        QuantStrategyLifecycle.AdmissionCriteria criteria =
                parseCriteria(input.get("admissionCriteria"));
        String evidenceTaskId = evidence(input, "evidenceTaskId");
        Long budgetEndsAt = budgetEnd(input.get("researchBudgetEndsAt"));
        ObjectNode strategy = strategyNode(templateId, instId, bar, parameters);
        String strategyDigest = digest(strategy);
        ObjectNode content = mapper.createObjectNode().put("strategyKey", strategyKey)
                .put("displayName", displayName);
        content.set("strategy", strategy);
        String contentDigest = digest(content);
        String admissionJson = write(criteriaNode(criteria));
        String admissionDigest = digest(criteriaNode(criteria));
        ObjectNode fingerprint = content.deepCopy();
        fingerprint.set("admissionCriteria", criteriaNode(criteria));
        fingerprint.put("evidenceTaskId", evidenceTaskId);
        if (budgetEndsAt == null) fingerprint.putNull("researchBudgetEndsAt");
        else fingerprint.put("researchBudgetEndsAt", Instant.ofEpochMilli(budgetEndsAt).toString());
        String requestDigest = digest(fingerprint);

        Optional<QuantStrategyLifecycleRepository.VersionRow> existing =
                repository.versionByRequestId(requestId);
        if (existing.isPresent()) {
            if (!requestDigest.equals(existing.get().creationRequestDigest())) {
                throw conflict("同一 requestId 已用于不同的冻结版本内容。");
            }
            return createdResponse(verifiedVersion(existing.get().versionId()), true);
        }

        Instant now = clock.instant();
        if (budgetEndsAt != null && !Instant.ofEpochMilli(budgetEndsAt).isAfter(now)) {
            throw bad("研究预算到期时间必须晚于当前时间。");
        }
        try {
            Created created = transactions.execute(status -> {
                String versionId = UUID.randomUUID().toString();
                String eventId = UUID.randomUUID().toString();
                int versionNo = repository.nextVersionNo(strategyKey);
                QuantStrategyLifecycleRepository.VersionRow version =
                        new QuantStrategyLifecycleRepository.VersionRow(
                                versionId, requestId, requestDigest, strategyKey, versionNo,
                                displayName, templateId, instId, bar, write(parameters), strategyDigest,
                                contentDigest, admissionJson, admissionDigest, evidenceTaskId,
                                budgetEndsAt, now.toEpochMilli(), actorValue);
                repository.insertVersion(version);
                repository.insertLifecycle(new QuantStrategyLifecycleRepository.LifecycleRow(
                        versionId, QuantStrategyLifecycle.State.RESEARCH.name(), 0L, null, null,
                        budgetEndsAt, 0, now.toEpochMilli(), actorValue,
                        "冻结策略版本并登记研究状态。", eventId));
                ObjectNode details = auditDetails(false, false);
                details.put("versionNo", versionNo).put("strategyDigest", strategyDigest);
                repository.insertEvent(new QuantStrategyLifecycleRepository.EventRow(
                        eventId, versionId, requestId, EVENT_CREATED, null,
                        QuantStrategyLifecycle.State.RESEARCH.name(), -1L, 0L, actorValue,
                        "冻结策略版本并登记研究状态。", evidenceTaskId, admissionDigest, versionNo,
                        contentDigest, admissionDigest, now.toEpochMilli(), null, write(details)));
                return new Created(version, eventId);
            });
            return createdResponse(verifiedVersion(created.version().versionId()), false);
        } catch (DuplicateKeyException duplicate) {
            Optional<QuantStrategyLifecycleRepository.VersionRow> raced =
                    repository.versionByRequestId(requestId);
            if (raced.isPresent()) {
                if (!requestDigest.equals(raced.get().creationRequestDigest())) {
                    throw conflict("同一 requestId 已用于不同的冻结版本内容。");
                }
                return createdResponse(verifiedVersion(raced.get().versionId()), true);
            }
            throw conflict("策略版本创建并发冲突，请使用新的 requestId 重试。");
        }
    }

    JsonNode bindEvidence(String versionId, JsonNode input, String actor) {
        requireEnabled();
        requireFields(input, EVIDENCE_BIND_FIELDS, "正式准入证据绑定");
        String actorValue = actor(actor);
        VerifiedVersion version = verifiedVersion(versionId);
        QuantStrategyLifecycle.EvidenceKind kind =
                QuantStrategyLifecycle.EvidenceKind.parse(input.path("kind").asText(""));
        if (kind == null) throw bad("kind 不是支持的准入证据类型。");
        String sourceType = text(input, "sourceType", 3, 32).toUpperCase(java.util.Locale.ROOT);
        if (!Set.of("RESEARCH_JOB", "OOS_VERSION", "FORWARD_OBSERVATION").contains(sourceType)) {
            throw bad("sourceType 必须是 RESEARCH_JOB、OOS_VERSION 或 FORWARD_OBSERVATION。");
        }
        String sourceId = text(input, "sourceId", 1, 160);
        String requestedSourceVersion = input.has("sourceVersion") && !input.get("sourceVersion").isNull()
                ? text(input, "sourceVersion", 0, 200) : "";
        String accountId = text(input, "accountId", 1, 128);
        String sessionId = input.has("sessionId") && !input.get("sessionId").isNull()
                ? text(input, "sessionId", 0, 128) : "";
        Instant now = clock.instant();
        ResolvedEvidence resolved = resolveEvidence(version, kind, sourceType, sourceId,
                requestedSourceVersion, accountId, sessionId, now);
        if (!requestedSourceVersion.isBlank()
                && !resolved.sourceVersion().equals(requestedSourceVersion)) {
            throw conflict("证据来源版本与请求不一致：服务端为 " + resolved.sourceVersion() + "。");
        }
        Optional<QuantStrategyLifecycleRepository.EvidenceRow> existing =
                repository.evidenceBySource(versionId, kind.name(), sourceType, sourceId);
        if (existing.isPresent()) {
            return evidenceBindResponse(evidenceJson(existing.get()), true);
        }
        String evidenceId = UUID.randomUUID().toString();
        ObjectNode payload = mapper.createObjectNode().put("evidenceId", evidenceId)
                .put("versionId", versionId).put("kind", kind.name())
                .put("sourceType", sourceType).put("sourceId", sourceId)
                .put("sourceVersion", resolved.sourceVersion())
                .put("accountId", resolved.accountId()).put("sessionId", resolved.sessionId())
                .put("verdict", resolved.verdict()).put("issuedAt", now.toString())
                .put("expiresAt", Instant.ofEpochMilli(resolved.expiresAtMs()).toString())
                .put("dataSnapshotDigest", resolved.dataSnapshotDigest());
        QuantStrategyLifecycleRepository.EvidenceRow candidate =
                new QuantStrategyLifecycleRepository.EvidenceRow(
                        evidenceId, versionId, kind.name(), sourceType, sourceId,
                        resolved.sourceVersion(), resolved.accountId(), resolved.sessionId(),
                        version.row().templateId(), version.row().instId(), version.row().bar(),
                        QuantIncomeAttribution.parametersDigest(version.parameters(), mapper),
                        version.row().strategyDigest(), resolved.dataSnapshotDigest(),
                        resolved.dataSnapshotJson(), resolved.verdict(),
                        now.toEpochMilli(), resolved.expiresAtMs(), resolved.payloadJson(),
                        "", actorValue, now.toEpochMilli());
        String evidenceDigest = evidenceDigest(candidate);
        candidate = new QuantStrategyLifecycleRepository.EvidenceRow(
                candidate.evidenceId(), candidate.versionId(), candidate.kind(),
                candidate.sourceType(), candidate.sourceId(), candidate.sourceVersion(),
                candidate.accountId(), candidate.sessionId(), candidate.templateId(),
                candidate.instId(), candidate.bar(), candidate.parametersDigest(),
                candidate.strategyDigest(), candidate.dataSnapshotDigest(),
                candidate.dataSnapshotJson(), candidate.verdict(), candidate.issuedAtMs(),
                candidate.expiresAtMs(), candidate.payloadJson(), evidenceDigest,
                candidate.createdBy(), candidate.createdAtMs());
        try {
            repository.insertEvidence(candidate);
        } catch (DuplicateKeyException duplicate) {
            return evidenceBindResponse(evidenceJson(repository.evidenceBySource(versionId,
                    kind.name(), sourceType, sourceId).orElseThrow()), true);
        }
        ObjectNode response = evidenceBindResponse(evidenceJson(candidate), false);
        response.put("executionRequested", false).put("accountMutation", false)
                .put("liveTradingEnabled", false);
        return response;
    }

    JsonNode previewTransition(String versionId, JsonNode input, String actor) {
        requireEnabled();
        requireFields(input, PREVIEW_FIELDS, "状态变更预览");
        String actorValue = actor(actor);
        long expectedRevision = nonNegativeLong(input, "expectedRevision");
        QuantStrategyLifecycle.State target = target(input.get("targetState"));
        String reason = reason(input);
        String evidenceTaskId = input.has("evidenceTaskId")
                ? evidence(input, "evidenceTaskId") : "formal-evidence";
        if (input.has("evidence")) {
            throw bad("机器判定必须绑定服务端正式证据 ID，不再接受前端 evidence 布尔值。");
        }
        Instant now = clock.instant();
        PreviewCreated preview = transactions.execute(status -> {
            VerifiedVersion version = verifiedVersion(versionId);
            QuantStrategyLifecycleRepository.LifecycleRow lifecycle =
                    repository.lifecycleForUpdate(versionId)
                            .orElseThrow(() -> notFound("未找到策略生命周期状态。"));
            requireRevision(lifecycle, expectedRevision);
            QuantStrategyLifecycle.State from = state(lifecycle.state());
            requireTransition(from, target, stateOrNull(lifecycle.pausedFromState()));
            EvidenceBundle bundle = evidenceBundle(input, version, from, target, actorValue, now);
            requireAdmission(target, version.criteria(), bundle.evidence());
            String evidenceJson = write(bundle.snapshot());
            String evidenceDigest = bundle.digest();
            String previewId = UUID.randomUUID().toString();
            long expiresAt = now.plusSeconds(properties.getPreviewTtlSeconds()).toEpochMilli();
            ObjectNode digestView = previewDigestView(versionId, from, target, expectedRevision,
                    actorValue, reason, evidenceTaskId, evidenceDigest);
            String requestDigest = digest(digestView);
            QuantStrategyLifecycleRepository.PreviewRow row =
                    new QuantStrategyLifecycleRepository.PreviewRow(
                            previewId, versionId, from.name(), target.name(), expectedRevision,
                            actorValue, reason, evidenceTaskId, evidenceJson, evidenceDigest,
                            requestDigest, now.toEpochMilli(), expiresAt, null, null, null);
            repository.insertPreview(row);
            return new PreviewCreated(row);
        });
        ObjectNode response = envelope(true);
        response.put("previewId", preview.row().previewId())
                .put("versionId", versionId)
                .put("fromState", preview.row().fromState())
                .put("targetState", preview.row().targetState())
                .put("expectedRevision", preview.row().expectedRevision())
                .put("evidenceTaskId", preview.row().evidenceTaskId())
                .put("evidenceDigest", preview.row().evidenceDigest())
                .put("createdAt", Instant.ofEpochMilli(preview.row().createdAtMs()).toString())
                .put("expiresAt", Instant.ofEpochMilli(preview.row().expiresAtMs()).toString())
                .put("executionRequested", false)
                .put("accountMutation", false)
                .put("liveTradingEnabled", false);
        response.set("evidence", parseObject(preview.row().evidenceJson(), "变更证据"));
        response.set("evidenceIds", parseObject(preview.row().evidenceJson(), "变更证据")
                .path("evidenceIds"));
        response.set("operationBoundary", boundary());
        return response;
    }

    JsonNode confirmTransition(String versionId, JsonNode input, String actor) {
        requireEnabled();
        requireFields(input, CONFIRM_FIELDS, "状态变更确认");
        String actorValue = actor(actor);
        String requestId = requestId(input, "requestId");
        String previewId = uuid(input, "previewId");
        long expectedRevision = nonNegativeLong(input, "expectedRevision");
        QuantStrategyLifecycle.State target = target(input.get("targetState"));
        String reason = reason(input);
        String evidenceTaskId = input.has("evidenceTaskId")
                ? evidence(input, "evidenceTaskId") : "formal-evidence";
        if (input.has("evidence")) {
            throw bad("机器判定必须绑定服务端正式证据 ID，不再接受前端 evidence 布尔值。");
        }
        Optional<QuantStrategyLifecycleRepository.EventRow> existing =
                repository.eventByRequestId(requestId);
        if (existing.isPresent()) {
            return duplicateTransition(existing.get(), versionId, previewId, target, expectedRevision,
                    reason, evidenceTaskId, existing.get().evidenceDigest());
        }
        try {
            TransitionResult result = transactions.execute(status -> {
                QuantStrategyLifecycleRepository.PreviewRow preview =
                        repository.previewForUpdate(previewId)
                                .orElseThrow(() -> notFound("未找到状态变更预览。"));
                if (!versionId.equals(preview.versionId())) {
                    throw conflict("预览令牌与策略版本不匹配。");
                }
                if (preview.consumedAtMs() != null) {
                    throw conflict("预览令牌已被使用，请重新生成预览。");
                }
                Instant now = clock.instant();
                if (now.toEpochMilli() >= preview.expiresAtMs()) {
                    throw new ResponseStatusException(HttpStatus.GONE,
                            "状态变更预览已过期，请重新读取版本并生成新预览。");
                }
                if (!preview.actor().equals(actorValue)) {
                    throw conflict("只有生成预览的同一操作员可以确认该变更。");
                }
                VerifiedVersion version = verifiedVersion(versionId);
                QuantStrategyLifecycleRepository.LifecycleRow lifecycle =
                        repository.lifecycleForUpdate(versionId)
                                .orElseThrow(() -> notFound("未找到策略生命周期状态。"));
                if (lifecycle.revision() != preview.expectedRevision()) {
                    throw conflict("版本已被其他请求修改，当前 revision=" + lifecycle.revision()
                            + "，请刷新后重新审批。");
                }
                if (!preview.fromState().equals(lifecycle.state())) {
                    throw conflict("当前状态已变更，请刷新后重新生成预览。");
                }
                QuantStrategyLifecycle.State from = state(lifecycle.state());
                requireTransition(from, target, stateOrNull(lifecycle.pausedFromState()));
                EvidenceBundle bundle = evidenceBundle(input, version, from, target, actorValue, now);
                requireAdmission(target, version.criteria(), bundle.evidence());
                if (!bundle.digest().equals(preview.evidenceDigest())) {
                    throw conflict("确认证据与已生成预览的证据摘要不一致，可能已过期或内容改变，请重新生成预览。");
                }
                ObjectNode digestView = previewDigestView(versionId, from, target,
                        expectedRevision, actorValue, reason, evidenceTaskId, bundle.digest());
                if (!preview.requestDigest().equals(digest(digestView))) {
                    throw conflict("确认请求与已生成预览的内容不一致，请重新生成预览。");
                }
                String eventId = UUID.randomUUID().toString();
                long targetRevision = lifecycle.revision() + 1L;
                String pausedFrom = target == QuantStrategyLifecycle.State.PAUSED
                        ? from.name() : null;
                Long observationStartedAt = lifecycle.observationStartedAtMs();
                if (target == QuantStrategyLifecycle.State.OBSERVING
                        && observationStartedAt == null) {
                    observationStartedAt = now.toEpochMilli();
                }
                ObjectNode details = auditDetails(true,
                        QuantStrategyLifecycle.transitionAllowed(from, target, stateOrNull(
                                lifecycle.pausedFromState()))
                                && QuantStrategyLifecycle.targets(from,
                                stateOrNull(lifecycle.pausedFromState())).contains(target)
                                && QuantStrategyLifecycle.newRiskAllowed(target, version.criteria()));
                details.put("expectedRevision", expectedRevision)
                        .put("previewExpiresAt", Instant.ofEpochMilli(preview.expiresAtMs()).toString())
                        .put("evidenceDigest", bundle.digest())
                        .put("newRiskAllowed", QuantStrategyLifecycle.newRiskAllowed(
                                target, version.criteria()))
                        .put("effectiveRevision", targetRevision)
                        .put("effectiveAt", now.toString())
                        .put("riskBoundaryInserted", target == QuantStrategyLifecycle.State.PAUSED
                                || target == QuantStrategyLifecycle.State.RETIRED
                                || target == QuantStrategyLifecycle.State.OBSERVING);
                details.set("evidenceIds", bundle.snapshot().path("evidenceIds"));
                details.set("evidence", bundle.snapshot().path("evidence"));
                if (bundle.manualReview() != null) {
                    details.set("manualReview", bundle.manualReview());
                }
                QuantStrategyLifecycleRepository.EventRow event =
                        new QuantStrategyLifecycleRepository.EventRow(
                                eventId, versionId, requestId, EVENT_TRANSITIONED, from.name(),
                                target.name(), lifecycle.revision(), targetRevision, actorValue,
                                reason, evidenceTaskId, bundle.digest(), version.row().versionNo(),
                                version.row().contentDigest(), version.row().admissionDigest(),
                                now.toEpochMilli(), previewId, write(details));
                int changed = repository.updateLifecycle(versionId, from.name(), lifecycle.revision(),
                        target.name(), targetRevision, pausedFrom, observationStartedAt, actorValue,
                        reason, eventId, now.toEpochMilli());
                if (changed != 1) {
                    throw conflict("并发审批冲突，版本状态已变更，请刷新后重试。");
                }
                repository.insertEvent(event);
                if (repository.consumePreview(previewId, requestId, eventId,
                        now.toEpochMilli()) != 1) {
                    throw conflict("预览令牌已被其他审批请求使用。");
                }
                if (bundle.manualReview() != null) {
                    String reviewId = UUID.randomUUID().toString();
                    ObjectNode reviewDigestView = mapper.createObjectNode()
                            .put("reviewId", reviewId).put("versionId", versionId)
                            .put("requestId", requestId).put("expectedRevision", expectedRevision)
                            .put("decision", bundle.manualReview().path("decision").asText())
                            .put("reviewer", actorValue)
                            .put("reason", bundle.manualReview().path("reason").asText())
                            .put("confirmedVersionId", versionId)
                            .put("contentDigest", version.row().contentDigest())
                            .put("admissionDigest", version.row().admissionDigest())
                            .put("evidenceBundleDigest", bundle.digest());
                    repository.insertManualReview(new QuantStrategyLifecycleRepository.ManualReviewRow(
                            reviewId, versionId, requestId, expectedRevision,
                            bundle.manualReview().path("decision").asText(), actorValue,
                            bundle.manualReview().path("reason").asText(), versionId,
                            version.row().contentDigest(), version.row().admissionDigest(),
                            bundle.digest(), digest(reviewDigestView), now.toEpochMilli()));
                }
                if (target == QuantStrategyLifecycle.State.PAUSED
                        || target == QuantStrategyLifecycle.State.RETIRED
                        || target == QuantStrategyLifecycle.State.OBSERVING) {
                    boolean blocked = target == QuantStrategyLifecycle.State.PAUSED
                            || target == QuantStrategyLifecycle.State.RETIRED;
                    java.util.ArrayList<QuantStrategyLifecycleRepository.BoundaryRow> boundaries =
                            new java.util.ArrayList<>();
                    for (QuantStrategyLifecycleRepository.BindingRow binding
                            : repository.bindings(versionId)) {
                        ObjectNode boundaryDetails = auditDetails(true, !blocked);
                        boundaryDetails.put("effectiveRevision", targetRevision)
                                .put("effectiveAt", now.toString())
                                .put("state", target.name())
                                .put("riskBlocked", blocked);
                        boundaries.add(new QuantStrategyLifecycleRepository.BoundaryRow(
                                UUID.randomUUID().toString(), versionId, binding.environment(),
                                binding.sessionId(), binding.accountId(), target.name(),
                                targetRevision, now.toEpochMilli(), blocked, actorValue, reason,
                                blocked ? "EFFECTIVE" : "RELEASED", null,
                                write(boundaryDetails)));
                    }
                    repository.insertBoundaries(boundaries);
                }
                return new TransitionResult(event);
            });
            return transitionResponse(result.event(), false);
        } catch (DuplicateKeyException duplicate) {
            Optional<QuantStrategyLifecycleRepository.EventRow> raced =
                    repository.eventByRequestId(requestId);
            if (raced.isPresent()) {
                return duplicateTransition(raced.get(), versionId, previewId, target,
                        expectedRevision, reason, evidenceTaskId, raced.get().evidenceDigest());
            }
            throw conflict("预览令牌已被其他审批请求使用。");
        }
    }

    JsonNode renewBudget(String versionId, JsonNode input, String actor) {
        requireEnabled();
        requireFields(input, RENEWAL_FIELDS, "研究预算续期");
        String actorValue = actor(actor);
        String requestId = requestId(input, "requestId");
        long expectedRevision = nonNegativeLong(input, "expectedRevision");
        Instant newEnd = instant(input, "newPeriodEndsAt");
        String reason = reason(input);
        String evidenceTaskId = evidence(input, "evidenceTaskId");
        Instant now = clock.instant();
        ObjectNode digestView = mapper.createObjectNode().put("versionId", versionId)
                .put("expectedRevision", expectedRevision).put("newPeriodEndsAt", newEnd.toString())
                .put("actor", actorValue).put("reason", reason)
                .put("evidenceTaskId", evidenceTaskId);
        String requestDigest = digest(digestView);
        Optional<QuantStrategyLifecycleRepository.RenewalRow> existing =
                repository.renewalByRequestId(requestId);
        if (existing.isPresent()) {
            return duplicateRenewal(existing.get(), versionId, requestDigest);
        }
        if (!newEnd.isAfter(now)) throw bad("续期后的研究预算到期时间必须晚于当前时间。");
        if (Duration.between(now, newEnd).toDays() > properties.getMaxBudgetRenewalDays()) {
            throw bad("研究预算续期不得超过 " + properties.getMaxBudgetRenewalDays() + " 天。");
        }
        try {
            RenewalResult result = transactions.execute(status -> {
                VerifiedVersion version = verifiedVersion(versionId);
                QuantStrategyLifecycleRepository.LifecycleRow lifecycle =
                        repository.lifecycleForUpdate(versionId)
                                .orElseThrow(() -> notFound("未找到策略生命周期状态。"));
                requireRevision(lifecycle, expectedRevision);
                if (QuantStrategyLifecycle.State.RETIRED.name().equals(lifecycle.state())) {
                    throw conflict("已淘汰版本不再续期研究预算。");
                }
                if (lifecycle.researchBudgetEndsAtMs() != null
                        && !newEnd.isAfter(Instant.ofEpochMilli(
                        lifecycle.researchBudgetEndsAtMs()))) {
                    throw conflict("新的研究预算到期时间必须晚于当前预算到期时间。");
                }
                String renewalId = UUID.randomUUID().toString();
                String eventId = UUID.randomUUID().toString();
                QuantStrategyLifecycleRepository.RenewalRow renewal =
                        new QuantStrategyLifecycleRepository.RenewalRow(
                                renewalId, versionId, requestId, requestDigest, actorValue, reason,
                                evidenceTaskId, lifecycle.researchBudgetEndsAtMs(),
                                newEnd.toEpochMilli(), now.toEpochMilli(), lifecycle.state(),
                                lifecycle.revision());
                repository.insertRenewal(renewal);
                ObjectNode details = auditDetails(false, false)
                        .put("stateChanged", false).put("promotion", false)
                        .put("budgetRenewalId", renewalId)
                        .put("newPeriodEndsAt", newEnd.toString());
                String emptyEvidenceDigest = digest(mapper.createObjectNode());
                repository.insertEvent(new QuantStrategyLifecycleRepository.EventRow(
                        eventId, versionId, requestId, EVENT_BUDGET_RENEWED, lifecycle.state(),
                        lifecycle.state(), lifecycle.revision(), lifecycle.revision(), actorValue,
                        reason, evidenceTaskId, emptyEvidenceDigest, version.row().versionNo(),
                        version.row().contentDigest(), version.row().admissionDigest(),
                        now.toEpochMilli(), null, write(details)));
                int changed = repository.updateBudget(versionId, lifecycle.revision(),
                        newEnd.toEpochMilli(), actorValue, reason, eventId, now.toEpochMilli());
                if (changed != 1) {
                    throw conflict("研究预算续期并发冲突，请刷新后重试。");
                }
                return new RenewalResult(renewal,
                        repository.lifecycle(versionId).orElseThrow());
            });
            return renewalResponse(result, false, true);
        } catch (DuplicateKeyException duplicate) {
            Optional<QuantStrategyLifecycleRepository.RenewalRow> raced =
                    repository.renewalByRequestId(requestId);
            if (raced.isPresent()) return duplicateRenewal(raced.get(), versionId, requestDigest);
            throw conflict("研究预算续期并发冲突，请使用新的 requestId 重试。");
        }
    }

    void rejectVersionMutation(String versionId) {
        verifiedVersion(versionId);
        throw conflict("策略版本在冻结后不可修改；任何参数或准入条件变化都必须创建新版本。");
    }

    @Override
    public boolean newRiskAllowed(OkxTradingEnvironment environment, String sessionId) {
        if (environment == OkxTradingEnvironment.REAL) return true;
        Optional<QuantStrategyLifecycleRepository.BindingRow> binding =
                repository.binding(environment.name(), sessionId);
        if (binding.isEmpty()) {
            if (!properties.isEnabled()) return false;
            QuantStrategyLifecycleRepository.SessionFacts facts =
                    repository.sessionFacts(environment.name(), sessionId).orElse(null);
            return facts != null && facts.createdAtMs() <= repository.legacyCutoffMs();
        }
        if (!properties.isEnabled()) return false;
        try {
            QuantStrategyLifecycleRepository.BindingRow bound = binding.get();
            boolean legacyBinding = "LEGACY_UNVERIFIED".equals(bound.managementClass())
                    && bound.boundAtMs() <= repository.legacyCutoffMs();
            if (!legacyBinding && (!"BOUND".equals(bound.bindingStatus())
                    || !"MANAGED".equals(bound.managementClass()))) return false;
            QuantStrategyLifecycleRepository.SessionFacts facts =
                    repository.sessionFacts(environment.name(), sessionId).orElse(null);
            if (facts == null || !facts.accountId().equals(bound.accountId())) return false;
            VerifiedVersion version = verifiedVersion(bound.versionId());
            if (!version.row().templateId().equals(facts.templateId())
                    || !version.row().instId().equals(facts.instId())
                    || !version.row().bar().equals(facts.bar())) return false;
            ObjectNode sessionParameters = parseObject(facts.parametersJson(), "运行实例参数") instanceof ObjectNode object
                    ? object : null;
            if (sessionParameters == null) return false;
            ObjectNode requested = strategyNode(facts.templateId(), facts.instId(), facts.bar(),
                    sessionParameters);
            if (!digest(requested).equals(version.row().strategyDigest())) return false;
            if (!legacyBinding && !bindingDigest(environment, sessionId, bound.accountId(), version)
                    .equals(bound.bindingDigest())) return false;
            QuantStrategyLifecycleRepository.LifecycleRow lifecycle =
                    repository.lifecycle(version.row().versionId()).orElse(null);
            if (lifecycle == null || !QuantStrategyLifecycle.newRiskAllowed(
                    state(lifecycle.state()), version.criteria())) return false;
            Optional<QuantStrategyLifecycleRepository.BoundaryRow> boundary =
                    repository.latestBoundary(environment.name(), sessionId);
            return boundary.isEmpty() || !boundary.get().riskBlocked();
        } catch (RuntimeException exception) {
            return false;
        }
    }

    @Override
    public BindingInfo bindingInfo(OkxTradingEnvironment environment, String sessionId) {
        if (environment == OkxTradingEnvironment.REAL) {
            return new BindingInfo(null, "REAL_INDEPENDENT", "UNMANAGED_REAL", null, null,
                    true, "实盘保持独立授权，不受第 28 项模拟盘生命周期绑定约束。");
        }
        Optional<QuantStrategyLifecycleRepository.BindingRow> binding =
                repository.binding(environment.name(), sessionId);
        boolean allowed = newRiskAllowed(environment, sessionId);
        if (binding.isPresent()) {
            QuantStrategyLifecycleRepository.BindingRow row = binding.get();
            return new BindingInfo(row.versionId(), row.bindingStatus(), row.managementClass(),
                    row.bindingDigest(), row.effectiveRevision(), allowed,
                    allowed ? "冻结版本绑定已校验，允许新增模拟风险。"
                            : "冻结版本绑定校验未通过或生命周期已阻断，新增模拟风险关闭。");
        }
        QuantStrategyLifecycleRepository.SessionFacts facts =
                repository.sessionFacts(environment.name(), sessionId).orElse(null);
        if (facts != null && facts.createdAtMs() <= repository.legacyCutoffMs()) {
            return new BindingInfo(null, "LEGACY_UNMANAGED", "LEGACY_COMPATIBLE", null, null,
                    allowed, "仅按部署前历史范围兼容为未绑定实例；不适用于新建实例。");
        }
        return new BindingInfo(null, "UNBOUND", "MANAGED", null, null, false,
                "受管模拟实例缺少冻结版本绑定，新增风险关闭。");
    }

    @Override
    public void requireSimulationStart(String versionId, OkxTradingEnvironment environment,
                                       String templateId, String instId, String bar,
                                       JsonNode parameters) {
        requireEnabled();
        if (environment != OkxTradingEnvironment.DEMO) {
            throw conflict("第 28 项只为模拟观察登记准入，不得用于实盘启动或开通实盘。");
        }
        VerifiedVersion version = verifiedVersion(versionId);
        QuantStrategyLifecycleRepository.LifecycleRow lifecycle =
                requiredLifecycle(versionId);
        if (!QuantStrategyLifecycle.newRiskAllowed(state(lifecycle.state()),
                version.criteria())) {
            throw conflict("策略生命周期不是可执行的模拟观察状态，已阻止启动新策略实例。");
        }
        if (!version.row().templateId().equals(templateId)
                || !version.row().instId().equals(instId)
                || !version.row().bar().equals(bar)) {
            throw conflict("交易启动请求与冻结策略版本的合约、周期或模板不一致。");
        }
        ObjectNode requested = strategyNode(templateId, instId, bar,
                mapper.valueToTree(parameters));
        if (!version.row().strategyDigest().equals(digest(requested))) {
            throw conflict("交易启动请求参数与冻结策略版本不一致；变更参数必须创建新版本。");
        }
    }

    @Override
    public void bindSession(String versionId, OkxTradingEnvironment environment,
                            String accountId, String sessionId, String actor) {
        requireEnabled();
        if (environment != OkxTradingEnvironment.DEMO) {
            throw conflict("策略生命周期只允许绑定模拟盘实例，不授权实盘。");
        }
        String actorValue = actor(actor);
        transactions.executeWithoutResult(status -> {
            VerifiedVersion version = verifiedVersion(versionId);
            QuantStrategyLifecycleRepository.LifecycleRow lifecycle =
                    repository.lifecycleForUpdate(versionId)
                            .orElseThrow(() -> notFound("未找到策略生命周期状态。"));
            if (!QuantStrategyLifecycle.newRiskAllowed(state(lifecycle.state()),
                    version.criteria())) {
                throw conflict("策略版本在启动确认前已暂停或不再满足模拟观察准入。");
            }
            Optional<QuantStrategyLifecycleRepository.BindingRow> existing =
                    repository.binding(environment.name(), sessionId);
            if (existing.isPresent()) {
                if (!existing.get().versionId().equals(versionId)) {
                    throw conflict("策略实例已绑定其他冻结版本，禁止覆盖绑定。");
                }
                return;
            }
            String bindingDigest = bindingDigest(environment, sessionId, accountId, version);
            repository.bindSession(new QuantStrategyLifecycleRepository.BindingRow(
                    environment.name(), sessionId, accountId, versionId, actorValue,
                    clock.millis(), "BOUND", "MANAGED", bindingDigest, lifecycle.revision()));
        });
    }

    private static String bindingDigest(OkxTradingEnvironment environment, String sessionId,
                                         String accountId, VerifiedVersion version) {
        ObjectNode binding = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        binding.put("environment", environment.name()).put("sessionId", sessionId)
                .put("accountId", accountId).put("versionId", version.row().versionId())
                .put("contentDigest", version.row().contentDigest())
                .put("strategyDigest", version.row().strategyDigest())
                .put("admissionDigest", version.row().admissionDigest());
        return digest(binding);
    }

    private ObjectNode summary(QuantStrategyLifecycleRepository.VersionRow row) {
        VerifiedVersion verified = verifiedVersion(row.versionId());
        QuantStrategyLifecycleRepository.LifecycleRow lifecycle = requiredLifecycle(row.versionId());
        ObjectNode summary = mapper.createObjectNode().put("versionId", row.versionId())
                .put("strategyKey", row.strategyKey()).put("versionNo", row.versionNo())
                .put("displayName", row.displayName()).put("templateId", row.templateId())
                .put("instId", row.instId()).put("bar", row.bar())
                .put("contentDigest", row.contentDigest())
                .put("strategyDigest", row.strategyDigest())
                .put("admissionDigest", row.admissionDigest())
                .put("evidenceTaskId", row.evidenceTaskId())
                .put("frozenAt", Instant.ofEpochMilli(row.frozenAtMs()).toString())
                .put("createdBy", row.createdBy());
        summary.set("lifecycle", lifecycleJson(verified, lifecycle));
        summary.set("operationBoundary", boundary());
        return summary;
    }

    private ObjectNode createdResponse(VerifiedVersion version, boolean duplicate) {
        ObjectNode response = envelope(true);
        response.set("version", versionJson(version));
        response.set("lifecycle", lifecycleJson(version, requiredLifecycle(
                version.row().versionId())));
        response.put("duplicate", duplicate)
                .put("executionRequested", false)
                .put("accountMutation", false)
                .put("liveTradingEnabled", false);
        response.set("operationBoundary", boundary());
        return response;
    }

    private ObjectNode transitionResponse(QuantStrategyLifecycleRepository.EventRow event,
                                          boolean duplicate) {
        ObjectNode response = envelope(true);
        response.set("event", eventJson(event));
        VerifiedVersion version = verifiedVersion(event.versionId());
        response.set("lifecycle", lifecycleJson(version, requiredLifecycle(event.versionId())));
        response.put("duplicate", duplicate)
                .put("executionRequested", false)
                .put("accountMutation", false)
                .put("liveTradingEnabled", false);
        response.set("operationBoundary", boundary());
        return response;
    }

    private ObjectNode duplicateTransition(QuantStrategyLifecycleRepository.EventRow event,
                                           String versionId, String previewId,
                                           QuantStrategyLifecycle.State target,
                                           long expectedRevision, String reason,
                                           String evidenceTaskId, String evidenceDigest) {
        if (!event.versionId().equals(versionId)
                || !previewId.equals(event.previewId())
                || !target.name().equals(event.toState())
                || event.fromRevision() != expectedRevision
                || !reason.equals(event.reason())
                || !evidenceTaskId.equals(event.evidenceTaskId())
                || !evidenceDigest.equals(event.evidenceDigest())) {
            throw conflict("同一 requestId 已用于不同的状态变更请求。");
        }
        return transitionResponse(event, true);
    }

    private ObjectNode renewalResponse(RenewalResult result, boolean duplicate,
                                       boolean stateUnchanged) {
        ObjectNode response = envelope(true);
        response.set("renewal", renewalJson(result.renewal()));
        response.set("lifecycleBefore", stateOnly(result.renewal().lifecycleState(),
                result.renewal().lifecycleRevision()));
        response.set("lifecycleAfter", lifecycleJson(verifiedVersion(result.renewal().versionId()),
                result.lifecycle()));
        response.put("duplicate", duplicate)
                .put("stateChanged", !stateUnchanged)
                .put("promotion", false)
                .put("executionRequested", false)
                .put("accountMutation", false)
                .put("liveTradingEnabled", false);
        response.set("operationBoundary", boundary());
        return response;
    }

    private ObjectNode duplicateRenewal(QuantStrategyLifecycleRepository.RenewalRow renewal,
                                        String versionId, String requestDigest) {
        if (!renewal.versionId().equals(versionId)
                || !renewal.requestDigest().equals(requestDigest)) {
            throw conflict("同一 requestId 已用于不同的研究预算续期请求。");
        }
        return renewalResponse(new RenewalResult(renewal, requiredLifecycle(versionId)),
                true, true);
    }

    private ObjectNode evidenceBindResponse(ObjectNode evidence, boolean duplicate) {
        ObjectNode response = envelope(true);
        response.set("evidence", evidence);
        response.put("duplicate", duplicate)
                .put("machineEvidence", true)
                .put("manualReviewSeparate", true)
                .put("executionRequested", false)
                .put("accountMutation", false)
                .put("liveTradingEnabled", false);
        response.set("operationBoundary", boundary());
        return response;
    }

    private ObjectNode evidenceJson(QuantStrategyLifecycleRepository.EvidenceRow row) {
        ObjectNode value = mapper.createObjectNode().put("evidenceId", row.evidenceId())
                .put("versionId", row.versionId()).put("kind", row.kind())
                .put("sourceType", row.sourceType()).put("sourceId", row.sourceId())
                .put("sourceVersion", row.sourceVersion()).put("accountId", row.accountId())
                .put("sessionId", row.sessionId()).put("templateId", row.templateId())
                .put("instId", row.instId()).put("bar", row.bar())
                .put("parametersDigest", row.parametersDigest())
                .put("strategyDigest", row.strategyDigest())
                .put("dataSnapshotDigest", row.dataSnapshotDigest())
                .put("verdict", row.verdict())
                .put("issuedAt", Instant.ofEpochMilli(row.issuedAtMs()).toString())
                .put("expiresAt", Instant.ofEpochMilli(row.expiresAtMs()).toString())
                .put("expired", row.expiresAtMs() <= clock.millis())
                .put("evidenceDigest", row.evidenceDigest())
                .put("createdBy", row.createdBy())
                .put("createdAt", Instant.ofEpochMilli(row.createdAtMs()).toString());
        value.set("dataSnapshot", parseObject(row.dataSnapshotJson(), "证据数据快照"));
        value.set("payload", parseObject(row.payloadJson(), "证据载荷"));
        return value;
    }

    String evidenceDigest(QuantStrategyLifecycleRepository.EvidenceRow row) {
        ObjectNode value = mapper.createObjectNode().put("schema", "V12.28B-evidence-1")
                .put("evidenceId", row.evidenceId()).put("versionId", row.versionId())
                .put("kind", row.kind()).put("sourceType", row.sourceType())
                .put("sourceId", row.sourceId()).put("sourceVersion", row.sourceVersion())
                .put("accountId", row.accountId()).put("sessionId", row.sessionId())
                .put("templateId", row.templateId()).put("instId", row.instId())
                .put("bar", row.bar()).put("parametersDigest", row.parametersDigest())
                .put("strategyDigest", row.strategyDigest())
                .put("dataSnapshotDigest", row.dataSnapshotDigest())
                .put("dataSnapshotJson", row.dataSnapshotJson()).put("verdict", row.verdict())
                .put("issuedAtMs", row.issuedAtMs()).put("expiresAtMs", row.expiresAtMs())
                .put("payloadJson", row.payloadJson()).put("createdBy", row.createdBy())
                .put("createdAtMs", row.createdAtMs());
        return digest(value);
    }

    private ObjectNode manualReviewJson(QuantStrategyLifecycleRepository.ManualReviewRow row) {
        return mapper.createObjectNode().put("reviewId", row.reviewId())
                .put("versionId", row.versionId()).put("requestId", row.requestId())
                .put("expectedRevision", row.expectedRevision())
                .put("decision", row.decision()).put("reviewer", row.reviewer())
                .put("reason", row.reason()).put("confirmedVersionId", row.confirmedVersionId())
                .put("contentDigest", row.contentDigest())
                .put("admissionDigest", row.admissionDigest())
                .put("evidenceBundleDigest", row.evidenceBundleDigest())
                .put("reviewDigest", row.reviewDigest())
                .put("createdAt", Instant.ofEpochMilli(row.createdAtMs()).toString());
    }

    private ObjectNode boundaryJson(QuantStrategyLifecycleRepository.BoundaryRow row) {
        ObjectNode value = mapper.createObjectNode().put("boundaryId", row.boundaryId())
                .put("versionId", row.versionId()).put("environment", row.environment())
                .put("sessionId", row.sessionId()).put("accountId", row.accountId())
                .put("state", row.state()).put("effectiveRevision", row.effectiveRevision())
                .put("effectiveAt", Instant.ofEpochMilli(row.effectiveAtMs()).toString())
                .put("riskBlocked", row.riskBlocked()).put("actor", row.actor())
                .put("reason", row.reason()).put("status", row.status());
        if (row.reconciledAtMs() == null) value.putNull("reconciledAt");
        else value.put("reconciledAt", Instant.ofEpochMilli(row.reconciledAtMs()).toString());
        value.set("details", parseObject(row.detailsJson(), "风险边界详情"));
        return value;
    }

    private ObjectNode bindingJson(QuantStrategyLifecycleRepository.BindingRow row) {
        return mapper.createObjectNode().put("environment", row.environment())
                .put("sessionId", row.sessionId()).put("accountId", row.accountId())
                .put("versionId", row.versionId()).put("boundBy", row.boundBy())
                .put("boundAt", Instant.ofEpochMilli(row.boundAtMs()).toString())
                .put("bindingStatus", row.bindingStatus())
                .put("managementClass", row.managementClass())
                .put("bindingDigest", row.bindingDigest());
    }

    private ObjectNode versionJson(VerifiedVersion verified) {
        QuantStrategyLifecycleRepository.VersionRow row = verified.row();
        ObjectNode version = mapper.createObjectNode().put("versionId", row.versionId())
                .put("requestId", row.requestId()).put("strategyKey", row.strategyKey())
                .put("versionNo", row.versionNo()).put("displayName", row.displayName())
                .put("templateId", row.templateId()).put("instId", row.instId())
                .put("bar", row.bar()).put("strategyDigest", row.strategyDigest())
                .put("contentDigest", row.contentDigest())
                .put("admissionDigest", row.admissionDigest())
                .put("evidenceTaskId", row.evidenceTaskId())
                .put("frozenAt", Instant.ofEpochMilli(row.frozenAtMs()).toString())
                .put("createdBy", row.createdBy())
                .put("immutable", true);
        version.set("parameters", verified.parameters());
        version.set("admissionCriteria", criteriaNode(verified.criteria()));
        if (row.researchBudgetEndsAtMs() == null) version.putNull("researchBudgetEndsAt");
        else version.put("researchBudgetEndsAt",
                Instant.ofEpochMilli(row.researchBudgetEndsAtMs()).toString());
        return version;
    }

    private ObjectNode lifecycleJson(VerifiedVersion version,
                                     QuantStrategyLifecycleRepository.LifecycleRow lifecycle) {
        ObjectNode value = stateOnly(lifecycle.state(), lifecycle.revision());
        value.put("label", state(lifecycle.state()).label())
                .put("pausedFromState", lifecycle.pausedFromState())
                .put("newRiskAllowed", QuantStrategyLifecycle.newRiskAllowed(
                        state(lifecycle.state()), version.criteria()))
                .put("budgetRenewalCount", lifecycle.budgetRenewalCount())
                .put("updatedAt", Instant.ofEpochMilli(lifecycle.updatedAtMs()).toString())
                .put("updatedBy", lifecycle.updatedBy())
                .put("reason", lifecycle.reason())
                .put("lastEventId", lifecycle.lastEventId());
        if (lifecycle.observationStartedAtMs() == null) value.putNull("observationStartedAt");
        else value.put("observationStartedAt",
                Instant.ofEpochMilli(lifecycle.observationStartedAtMs()).toString());
        if (lifecycle.researchBudgetEndsAtMs() == null) value.putNull("researchBudgetEndsAt");
        else value.put("researchBudgetEndsAt",
                Instant.ofEpochMilli(lifecycle.researchBudgetEndsAtMs()).toString());
        ArrayNode allowed = value.putArray("allowedTargets");
        for (QuantStrategyLifecycle.State target : QuantStrategyLifecycle.targets(
                state(lifecycle.state()), stateOrNull(lifecycle.pausedFromState()))) {
            allowed.add(target.name());
        }
        return value;
    }

    private ObjectNode stateOnly(String state, long revision) {
        return mapper.createObjectNode().put("state", state).put("revision", revision);
    }

    private ObjectNode eventJson(QuantStrategyLifecycleRepository.EventRow event) {
        ObjectNode value = mapper.createObjectNode().put("eventId", event.eventId())
                .put("versionId", event.versionId()).put("requestId", event.requestId())
                .put("eventType", event.eventType()).put("fromState", event.fromState())
                .put("toState", event.toState()).put("fromRevision", event.fromRevision())
                .put("toRevision", event.toRevision()).put("actor", event.actor())
                .put("reason", event.reason()).put("evidenceTaskId", event.evidenceTaskId())
                .put("evidenceDigest", event.evidenceDigest())
                .put("versionNo", event.versionNo()).put("contentDigest", event.contentDigest())
                .put("admissionDigest", event.admissionDigest())
                .put("occurredAt", Instant.ofEpochMilli(event.occurredAtMs()).toString());
        if (event.previewId() == null) value.putNull("previewId");
        else value.put("previewId", event.previewId());
        value.set("details", parseObject(event.detailsJson(), "事件详情"));
        return value;
    }

    private ObjectNode renewalJson(QuantStrategyLifecycleRepository.RenewalRow renewal) {
        ObjectNode value = mapper.createObjectNode().put("renewalId", renewal.renewalId())
                .put("versionId", renewal.versionId()).put("requestId", renewal.requestId())
                .put("actor", renewal.actor()).put("reason", renewal.reason())
                .put("evidenceTaskId", renewal.evidenceTaskId())
                .put("newPeriodEndsAt",
                        Instant.ofEpochMilli(renewal.newEndMs()).toString())
                .put("renewedAt", Instant.ofEpochMilli(renewal.renewedAtMs()).toString())
                .put("lifecycleStateAtRenewal", renewal.lifecycleState())
                .put("lifecycleRevisionAtRenewal", renewal.lifecycleRevision())
                .put("promotion", false);
        if (renewal.previousEndMs() == null) value.putNull("previousPeriodEndsAt");
        else value.put("previousPeriodEndsAt",
                Instant.ofEpochMilli(renewal.previousEndMs()).toString());
        return value;
    }

    private ObjectNode envelope(boolean enabled) {
        ObjectNode response = mapper.createObjectNode()
                .put("schemaVersion", QuantStrategyLifecycle.SCHEMA_VERSION)
                .put("task", 28)
                .put("enabled", enabled)
                .put("mode", "java-control-plane")
                .put("executionMode", "none");
        ObjectNode permissions = response.putObject("permissions");
        permissions.put("operatorOnly", true).put("orders", false).put("live", false)
                .put("aiOverride", false);
        ObjectNode effects = response.putObject("sideEffects");
        effects.put("orderRequests", 0).put("accountMutations", 0)
                .put("liveTradingEnabled", false).put("existingAccountStateChanged", false);
        ArrayNode states = response.putArray("states");
        for (QuantStrategyLifecycle.State state : QuantStrategyLifecycle.State.values()) {
            states.addObject().put("id", state.name()).put("label", state.label());
        }
        return response;
    }

    private EvidenceBundle evidenceBundle(JsonNode input, VerifiedVersion version,
                                          QuantStrategyLifecycle.State from,
                                          QuantStrategyLifecycle.State target,
                                          String actor, Instant now) {
        JsonNode raw = input.get("evidenceIds");
        if (raw != null && !raw.isNull() && !raw.isArray()) {
            throw bad("evidenceIds 必须是正式证据 ID 数组。");
        }
        if (raw != null && raw.size() > 50) throw bad("一次最多绑定 50 条正式证据。");
        Map<String, QuantStrategyLifecycleRepository.EvidenceRow> selected = new java.util.TreeMap<>();
        if (raw != null) {
            for (JsonNode item : raw) {
                if (item == null || !item.isObject()) throw bad("evidenceIds 每项必须包含 kind 与 evidenceId。");
                item.fieldNames().forEachRemaining(field -> {
                    if (!Set.of("kind", "evidenceId").contains(field)) {
                        throw bad("evidenceIds 不支持字段：" + field + "。");
                    }
                });
                QuantStrategyLifecycle.EvidenceKind kind =
                        QuantStrategyLifecycle.EvidenceKind.parse(item.path("kind").asText(""));
                if (kind == null) throw bad("正式证据 kind 无效。");
                String evidenceIdValue = item.path("evidenceId").asText("");
                try {
                    evidenceIdValue = UUID.fromString(evidenceIdValue).toString();
                } catch (IllegalArgumentException exception) {
                    throw bad("evidenceId 必须是服务端签发的 UUID。");
                }
                String evidenceId = evidenceIdValue;
                if (selected.containsKey(kind.name())) {
                    throw bad("同一准入门槛只能绑定一条正式证据：" + kind.name() + "。");
                }
                QuantStrategyLifecycleRepository.EvidenceRow row = repository.evidence(evidenceId)
                        .orElseThrow(() -> conflict("正式证据不存在：" + evidenceId + "。"));
                validateEvidence(version, kind, row, now);
                selected.put(kind.name(), row);
            }
        }
        QuantStrategyLifecycle.AdmissionEvidence evidence = admissionFromEvidence(selected);
        boolean manualRequired = from == QuantStrategyLifecycle.State.PENDING_MANUAL_REVIEW
                && (target == QuantStrategyLifecycle.State.OBSERVING
                || target == QuantStrategyLifecycle.State.RETIRED);
        JsonNode manualNode = input.get("manualReview");
        ObjectNode manual = null;
        if (manualRequired) {
            if (manualNode == null || !manualNode.isObject()) {
                throw conflict("从待人工评审迁移必须单独提交人工审核确认，包含 decision 与理由。");
            }
            manualNode.fieldNames().forEachRemaining(field -> {
                if (!Set.of("decision", "reason").contains(field)) {
                    throw bad("manualReview 仅接受服务端可审计的 decision 与 reason，审核人由登录主体记录。");
                }
            });
            String decision = manualNode.path("decision").asText("").trim().toUpperCase(java.util.Locale.ROOT);
            String expectedDecision = target == QuantStrategyLifecycle.State.OBSERVING ? "APPROVE" : "REJECT";
            if (!expectedDecision.equals(decision)) {
                throw conflict("人工审核 decision 与目标状态不一致，应为 " + expectedDecision + "。");
            }
            String manualReason = manualNode.path("reason").asText("").trim().replaceAll("\\s+", " ");
            if (manualReason.length() < 4 || manualReason.length() > 500) {
                throw bad("人工审核理由长度必须在 4 至 500 之间。");
            }
            manual = mapper.createObjectNode().put("decision", decision)
                    .put("reviewer", actor).put("reason", manualReason)
                    .put("confirmedVersionId", version.row().versionId())
                    .put("contentDigest", version.row().contentDigest())
                    .put("admissionDigest", version.row().admissionDigest());
        } else if (manualNode != null && !manualNode.isNull()) {
            throw bad("只有待人工评审后的迁移可以提交 manualReview。");
        }
        ObjectNode snapshot = mapper.createObjectNode().put("schemaVersion", "V12.28B-evidence-1")
                .put("versionId", version.row().versionId());
        ArrayNode ids = snapshot.putArray("evidenceIds");
        ArrayNode evidenceArray = snapshot.putArray("evidence");
        for (Map.Entry<String, QuantStrategyLifecycleRepository.EvidenceRow> entry : selected.entrySet()) {
            ids.addObject().put("kind", entry.getKey()).put("evidenceId", entry.getValue().evidenceId());
            evidenceArray.add(evidenceJson(entry.getValue()));
        }
        if (manual == null) snapshot.putNull("manualReview"); else snapshot.set("manualReview", manual);
        return new EvidenceBundle(evidence, snapshot, digest(snapshot), manual);
    }

    private void validateEvidence(VerifiedVersion version, QuantStrategyLifecycle.EvidenceKind kind,
                                  QuantStrategyLifecycleRepository.EvidenceRow row, Instant now) {
        if (!version.row().versionId().equals(row.versionId()) || !kind.name().equals(row.kind())) {
            throw conflict("正式证据不属于该策略版本或门槛类型：" + row.evidenceId() + "。");
        }
        if (!"PASSED".equals(row.verdict())) {
            throw conflict("正式证据判定不是通过：" + row.kind() + "。");
        }
        if (row.expiresAtMs() <= now.toEpochMilli()) {
            throw conflict("正式证据已过期，请重新生成并绑定：" + row.kind() + "。");
        }
        if (!evidenceDigest(row).equals(row.evidenceDigest())) {
            throw conflict("正式证据摘要校验失败，证据可能被篡改：" + row.evidenceId() + "。");
        }
        if (!version.row().templateId().equals(row.templateId())
                || !version.row().instId().equals(row.instId())
                || !version.row().bar().equals(row.bar())
                || !version.row().strategyDigest().equals(row.strategyDigest())
                || !QuantIncomeAttribution.parametersDigest(version.parameters(), mapper)
                        .equals(row.parametersDigest())) {
            throw conflict("正式证据的策略模板、合约、周期或参数摘要与冻结版本不一致。");
        }
        if (!row.sessionId().isBlank()) {
            QuantStrategyLifecycleRepository.BindingRow binding =
                    repository.binding("DEMO", row.sessionId()).orElseThrow(() ->
                            conflict("正式证据引用的模拟实例尚未绑定冻结版本：" + row.sessionId() + "。"));
            if (!row.versionId().equals(binding.versionId())
                    || !row.accountId().equals(binding.accountId())) {
                throw conflict("正式证据的实例、账户或版本绑定不一致。");
            }
            QuantStrategyLifecycleRepository.SessionFacts facts =
                    repository.sessionFacts("DEMO", row.sessionId()).orElseThrow(() ->
                            conflict("正式证据引用的模拟实例不存在或已不可读。"));
            if (!row.accountId().equals(facts.accountId())) {
                throw conflict("正式证据的账户与模拟实例账户不一致。");
            }
        }
    }

    private static QuantStrategyLifecycle.AdmissionEvidence admissionFromEvidence(
            Map<String, QuantStrategyLifecycleRepository.EvidenceRow> selected) {
        java.util.function.Predicate<QuantStrategyLifecycle.EvidenceKind> passed = kind ->
                selected.containsKey(kind.name()) && "PASSED".equals(selected.get(kind.name()).verdict());
        return new QuantStrategyLifecycle.AdmissionEvidence(
                passed.test(QuantStrategyLifecycle.EvidenceKind.RESEARCH),
                passed.test(QuantStrategyLifecycle.EvidenceKind.OUT_OF_SAMPLE),
                passed.test(QuantStrategyLifecycle.EvidenceKind.COST_STRESS),
                passed.test(QuantStrategyLifecycle.EvidenceKind.RISK_POLICY),
                passed.test(QuantStrategyLifecycle.EvidenceKind.CANDIDATE_REVIEW),
                passed.test(QuantStrategyLifecycle.EvidenceKind.DEMO_RISK),
                passed.test(QuantStrategyLifecycle.EvidenceKind.OBSERVATION_MINIMUM),
                passed.test(QuantStrategyLifecycle.EvidenceKind.RECONCILIATION),
                false);
    }

    private ResolvedEvidence resolveEvidence(VerifiedVersion version,
                                             QuantStrategyLifecycle.EvidenceKind kind,
                                             String sourceType, String sourceId, String sourceVersion,
                                             String accountId, String sessionId, Instant now) {
        return switch (sourceType) {
            case "RESEARCH_JOB" -> resolveResearchJob(version, kind, sourceId, accountId, now);
            case "OOS_VERSION" -> resolveOutOfSample(version, kind, sourceId, sourceVersion, accountId,
                    sessionId, now);
            case "FORWARD_OBSERVATION" -> resolveForwardObservation(version, kind, sourceId,
                    accountId, sessionId, now);
            default -> throw bad("不支持的正式证据来源：" + sourceType + "。");
        };
    }

    private ResolvedEvidence resolveResearchJob(VerifiedVersion version,
                                                QuantStrategyLifecycle.EvidenceKind kind,
                                                String sourceId, String accountId, Instant now) {
        if (kind == QuantStrategyLifecycle.EvidenceKind.OBSERVATION_MINIMUM
                || kind == QuantStrategyLifecycle.EvidenceKind.RECONCILIATION) {
            throw conflict("模拟观察门槛必须绑定第 29 项独立冻结验收结果，不能由研究作业代替。");
        }
        QuantResearchJobRepository jobs = researchJobs == null ? null : researchJobs.getIfAvailable();
        if (jobs == null) throw conflict("正式研究作业证据源不可用，已阻断证据绑定。");
        QuantResearchJobRepository.JobRow job = jobs.findById(sourceId)
                .orElseThrow(() -> conflict("未找到正式研究作业证据：" + sourceId + "。"));
        if (!"SUCCEEDED".equals(job.status())) throw conflict("研究作业尚未成功完成，不能作为准入证据。");
        if (!accountId.equals(job.ownerAccountId())) throw conflict("研究作业所属账户与证据请求不一致。");
        if (!version.row().templateId().equals(job.strategyTemplateId())) {
            throw conflict("研究作业策略模板与冻结版本不一致。");
        }
        if (job.resultJson() == null || job.resultJson().isBlank()) throw conflict("研究作业缺少正式结果。");
        ObjectNode result = (ObjectNode) parseObject(job.resultJson(), "研究作业结果");
        if (!version.row().instId().equals(result.path("instId").asText())
                || !version.row().bar().equals(result.path("bar").asText())) {
            throw conflict("研究作业结果的合约或周期与冻结版本不一致。");
        }
        String verdict = result.path("verdict").asText(result.path("status").asText(""));
        boolean passed = result.path("passed").asBoolean(false)
                || Set.of("PASSED", "SUCCEEDED", "COMPLETED").contains(verdict.toUpperCase(java.util.Locale.ROOT));
        if (!passed) throw conflict("研究作业正式判定未通过。");
        String requiredFlag = switch (kind) {
            case OUT_OF_SAMPLE -> "outsideSamplePassed";
            case COST_STRESS -> "costStressPassed";
            case RISK_POLICY -> "riskPolicyPassed";
            case CANDIDATE_REVIEW -> "candidateReviewPassed";
            case DEMO_RISK -> "demoRiskApproved";
            default -> null;
        };
        if (requiredFlag != null && !result.path(requiredFlag).asBoolean(false)) {
            throw conflict("研究作业结果未包含通过的 " + requiredFlag + "，不能作为该门槛正式证据。");
        }
        String resultDigest = digest(result);
        ObjectNode snapshot = mapper.createObjectNode().put("jobId", job.id())
                .put("inputDigest", job.inputDigest()).put("resultDigest", resultDigest)
                .put("status", job.status()).put("verdict", verdict);
        String sourceVersion = (job.algorithmVersion() + ":" + job.strategyVersion());
        if (sourceVersion.length() > 200) sourceVersion = sourceVersion.substring(0, 200);
        return new ResolvedEvidence(sourceVersion, job.ownerAccountId(), "", write(snapshot), "PASSED",
                now.plusSeconds(properties.getEvidenceTtlSeconds()).toEpochMilli(),
                job.inputDigest(), write(snapshot), write(result));
    }

    private ResolvedEvidence resolveOutOfSample(VerifiedVersion version,
                                                QuantStrategyLifecycle.EvidenceKind kind,
                                                String sourceId, String sourceVersion,
                                                String accountId, String sessionId, Instant now) {
        if (kind != QuantStrategyLifecycle.EvidenceKind.OUT_OF_SAMPLE) {
            throw conflict("OOS_VERSION 来源只能绑定样本外门槛证据。");
        }
        if (!sessionId.isBlank()) throw bad("样本外证据不接受 sessionId。");
        if (sourceVersion == null || sourceVersion.isBlank()) {
            throw bad("OOS_VERSION 证据必须提供 sourceVersion（版本号）。");
        }
        QuantOutOfSampleRepository repositoryOos = outOfSample == null ? null : outOfSample.getIfAvailable();
        if (repositoryOos == null) throw conflict("样本外正式证据源不可用，已阻断证据绑定。");
        QuantOutOfSampleRepository.Task task = repositoryOos.findTask(sourceId)
                .orElseThrow(() -> conflict("未找到样本外正式任务：" + sourceId + "。"));
        if (!accountId.equals(task.ownerAccountId())) throw conflict("样本外任务所属账户与证据请求不一致。");
        if (!version.row().templateId().equals(task.templateId())
                || !version.row().instId().equals(task.instId())
                || !version.row().bar().equals(task.bar())) {
            throw conflict("样本外任务的模板、合约或周期与冻结版本不一致。");
        }
        int versionNumber;
        try {
            versionNumber = Integer.parseInt(sourceVersion.trim());
        } catch (NumberFormatException exception) {
            throw bad("OOS_VERSION 的 sourceVersion 必须是整数版本号。");
        }
        if (versionNumber < 1) throw bad("OOS_VERSION 的 sourceVersion 必须大于 0。");
        QuantOutOfSampleRepository.Version oosVersion = repositoryOos
                .findVersion(task.taskId(), versionNumber)
                .orElseThrow(() -> conflict("未找到样本外正式版本：v" + versionNumber + "。"));
        if (!"READY_FOR_HOLDOUT".equals(oosVersion.status())
                && !"COMPLETED".equals(oosVersion.status())) {
            throw conflict("样本外版本尚未完成冻结或留出验收：" + oosVersion.status() + "。");
        }
        QuantOutOfSampleRepository.Claim claim = repositoryOos.findClaim(task.holdoutKey())
                .orElseThrow(() -> conflict("样本外留出验收尚未打开，缺少正式结果。"));
        if (!task.taskId().equals(claim.taskId())
                || claim.versionNumber() != versionNumber
                || !Set.of("COMPLETED", "VIEWED").contains(claim.status())
                || claim.resultJson() == null || claim.resultJson().isBlank()) {
            throw conflict("样本外留出验收未完成或不属于该版本。");
        }
        ObjectNode result = (ObjectNode) parseObject(claim.resultJson(), "样本外验收结果");
        if (!"COMPLETED".equals(result.path("status").asText())
                || !result.path("holdout").path("independent").asBoolean(false)) {
            throw conflict("样本外留出验收未确认独立样本，不能作为正式证据。");
        }
        String resultDigest = QuantOutOfSampleSupport.digest(result, mapper);
        if (!resultDigest.equals(claim.resultDigest())
                || !resultDigest.equals(oosVersion.resultDigest() == null
                ? resultDigest : oosVersion.resultDigest())) {
            throw conflict("样本外验收结果摘要不一致，证据可能被篡改。");
        }
        ObjectNode snapshot = mapper.createObjectNode().put("taskId", task.taskId())
                .put("version", versionNumber).put("planDigest", task.planDigest())
                .put("inputDigest", claim.inputDigest()).put("resultDigest", resultDigest)
                .put("holdoutKey", task.holdoutKey()).put("independent", true);
        snapshot.set("dataRange", result.path("dataRange"));
        return new ResolvedEvidence(Integer.toString(versionNumber), task.ownerAccountId(), "",
                write(snapshot), "PASSED",
                now.plusSeconds(properties.getEvidenceTtlSeconds()).toEpochMilli(),
                claim.inputDigest(), write(snapshot), write(result));
    }

    private ResolvedEvidence resolveForwardObservation(VerifiedVersion version,
                                                       QuantStrategyLifecycle.EvidenceKind kind,
                                                       String sourceId, String accountId,
                                                       String sessionId, Instant now) {
        if (kind != QuantStrategyLifecycle.EvidenceKind.OBSERVATION_MINIMUM
                && kind != QuantStrategyLifecycle.EvidenceKind.RECONCILIATION) {
            throw conflict("第 29 项冻结验收结果只能绑定模拟观察期与对账门槛。");
        }
        QuantStrategyForwardEvidenceSource forward = forwardValidation == null
                ? null : forwardValidation.getIfAvailable();
        if (forward == null) throw conflict("第 29 项独立冻结验收结果尚未交付或服务不可用，缺少正式证据并已阻断。");
        JsonNode report;
        try {
            report = forward.report(sourceId);
        } catch (RuntimeException exception) {
            throw conflict("第 29 项冻结验收结果不可读取："
                    + (exception.getMessage() == null ? "证据缺失" : exception.getMessage()));
        }
        if (report == null || report.isNull()) {
            throw conflict("第 29 项独立冻结验收结果尚未交付或服务不可用，缺少正式证据并已阻断。");
        }
        if (!report.path("enabled").asBoolean(false)
                || !"FORWARD_OBSERVATION".equals(report.path("scope").asText())
                || !"DEMO".equals(report.path("environment").asText())) {
            throw conflict("第 29 项尚无可用的独立冻结验收结果，缺少正式证据并已阻断。");
        }
        if (!"PASSED".equals(report.path("status").asText())
                || !report.path("passed").asBoolean(false)
                || !report.path("durationSatisfied").asBoolean(false)
                || !report.path("sampleSatisfied").asBoolean(false)
                || report.path("requiresNewObservation").asBoolean(true)
                || !report.path("integrityFailures").isArray()
                || report.path("integrityFailures").size() != 0
                || !report.path("passFailures").isArray()
                || report.path("passFailures").size() != 0) {
            throw conflict("第 29 项冻结验收结果未通过或包含完整性失败，不能作为准入证据。");
        }
        String observedSession = report.path("strategy").path("sessionId").asText("");
        if (!sessionId.equals(observedSession)) {
            throw conflict("第 29 项验收结果的策略实例与证据请求不一致。");
        }
        QuantStrategyLifecycleRepository.BindingRow binding =
                repository.binding("DEMO", sessionId).orElseThrow(() ->
                        conflict("第 29 项验收实例尚未绑定冻结版本，缺少正式证据并已阻断。"));
        if (!version.row().versionId().equals(binding.versionId())
                || !accountId.equals(binding.accountId())) {
            throw conflict("第 29 项验收结果绑定的账户、实例或冻结版本不一致。");
        }
        QuantStrategyLifecycleRepository.SessionFacts facts =
                repository.sessionFacts("DEMO", sessionId).orElseThrow(() ->
                        conflict("第 29 项验收实例不存在或已不可读。"));
        if (!facts.accountId().equals(accountId)) throw conflict("第 29 项验收实例账户不一致。");
        if (!version.row().templateId().equals(report.path("strategy").path("templateId").asText())
                || !version.row().instId().equals(report.path("strategy").path("instId").asText())
                || !version.row().bar().equals(report.path("strategy").path("bar").asText())
                || !QuantIncomeAttribution.parametersDigest(version.parameters(), mapper)
                        .equals(report.path("strategy").path("parametersDigest").asText())) {
            throw conflict("第 29 项验收结果的策略版本、合约、周期或参数摘要与冻结版本不一致。");
        }
        String lastSampled = report.path("lastSampledAt").asText("");
        Instant sampledAt;
        try {
            sampledAt = Instant.parse(lastSampled);
        } catch (RuntimeException exception) {
            throw conflict("第 29 项验收结果缺少有效采样时间，不能作为准入证据。");
        }
        long gapSeconds = report.path("criteria").path("maxEvidenceGapSeconds").asLong(0);
        if (gapSeconds < 60) throw conflict("第 29 项验收结果缺少有效采样有效期标准。");
        long ttlEnd = now.plusSeconds(properties.getEvidenceTtlSeconds()).toEpochMilli();
        long sampleEnd = sampledAt.plusSeconds(gapSeconds).toEpochMilli();
        long expiresAt = Math.min(ttlEnd, sampleEnd);
        if (expiresAt <= now.toEpochMilli()) throw conflict("第 29 项验收采样已超出有效期，证据过期并已阻断。");
        ObjectNode snapshot = mapper.createObjectNode()
                .put("observationId", report.path("observationId").asText())
                .put("accountId", report.path("accountId").asText())
                .put("status", report.path("status").asText())
                .put("runHealth", report.path("runHealth").asText())
                .put("lastSampledAt", lastSampled);
        snapshot.set("strategy", report.path("strategy"));
        snapshot.set("criteria", report.path("criteria"));
        snapshot.set("metrics", report.path("metrics"));
        snapshot.putArray("integrityFailures");
        snapshot.putArray("passFailures");
        String sourceVersion = report.path("criteria").path("criteriaDigest").asText()
                + ":" + lastSampled;
        if (sourceVersion.length() > 200) sourceVersion = sourceVersion.substring(0, 200);
        return new ResolvedEvidence(sourceVersion, accountId, sessionId, write(snapshot),
                "PASSED", expiresAt, digest(snapshot), write(snapshot), write(report));
    }

    private ObjectNode boundary() {
        return mapper.createObjectNode()
                .put("executionRequested", false)
                .put("accountMutation", false)
                .put("liveTradingEnabled", false)
                .put("manualReviewDoesNotPromote", true)
                .put("researchBudgetRenewalIsNotPromotion", true);
    }

    private ObjectNode auditDetails(boolean stateChanged, boolean newRiskAllowed) {
        return mapper.createObjectNode().put("stateChanged", stateChanged)
                .put("newRiskAllowed", newRiskAllowed)
                .put("executionRequested", false)
                .put("accountMutation", false)
                .put("liveTradingEnabled", false);
    }

    private ObjectNode previewDigestView(String versionId, QuantStrategyLifecycle.State from,
                                         QuantStrategyLifecycle.State target, long expectedRevision,
                                         String actor, String reason, String evidenceTaskId,
                                         String evidenceDigest) {
        ObjectNode view = mapper.createObjectNode().put("versionId", versionId)
                .put("fromState", from.name())
                .put("targetState", target.name()).put("expectedRevision", expectedRevision)
                .put("actor", actor).put("reason", reason).put("evidenceTaskId", evidenceTaskId)
                .put("evidenceDigest", evidenceDigest);
        return view;
    }

    private VerifiedVersion verifiedVersion(String versionId) {
        QuantStrategyLifecycleRepository.VersionRow row = repository.version(versionId)
                .orElseThrow(() -> notFound("未找到冻结策略版本。"));
        JsonNode parameters = parseObject(row.parametersJson(), "冻结参数");
        ObjectNode strategy = strategyNode(row.templateId(), row.instId(), row.bar(), parameters);
        if (!digest(strategy).equals(row.strategyDigest())) {
            throw conflict("冻结版本的策略参数摘要不一致，已拒绝继续使用。");
        }
        ObjectNode content = mapper.createObjectNode().put("strategyKey", row.strategyKey())
                .put("displayName", row.displayName());
        content.set("strategy", strategy);
        if (!digest(content).equals(row.contentDigest())) {
            throw conflict("冻结版本内容摘要不一致，版本可能被修改。");
        }
        QuantStrategyLifecycle.AdmissionCriteria criteria = parseCriteria(
                parseObject(row.admissionJson(), "冻结准入条件"));
        if (!digest(criteriaNode(criteria)).equals(row.admissionDigest())) {
            throw conflict("冻结准入条件摘要不一致，版本可能被修改。");
        }
        return new VerifiedVersion(row, parameters, criteria);
    }

    private QuantStrategyLifecycleRepository.LifecycleRow requiredLifecycle(String versionId) {
        return repository.lifecycle(versionId)
                .orElseThrow(() -> new IllegalStateException("策略版本缺少生命周期状态。"));
    }

    private static ObjectNode strategyNode(String templateId, String instId, String bar,
                                           JsonNode parameters) {
        ObjectNode strategy = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        strategy.put("templateId", templateId).put("instId", instId).put("bar", bar);
        strategy.set("parameters", digestNumbers(parameters));
        return strategy;
    }

    private static JsonNode digestNumbers(JsonNode node) {
        if (node == null || node.isNull()) return node;
        if (node.isNumber()) {
            return com.fasterxml.jackson.databind.node.TextNode.valueOf(
                    node.decimalValue().stripTrailingZeros().toPlainString());
        }
        if (node.isArray()) {
            ArrayNode result = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
            node.forEach(item -> result.add(digestNumbers(item)));
            return result;
        }
        if (node.isObject()) {
            ObjectNode result =
                    com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
            node.fields().forEachRemaining(entry ->
                    result.set(entry.getKey(), digestNumbers(entry.getValue())));
            return result;
        }
        return node;
    }

    private ObjectNode normalizedParameters(JsonNode raw, String templateId, String instId,
                                            String bar) {
        if (raw != null && (!raw.isObject() || raw.size() > 16)) {
            throw bad("策略参数必须是最多 16 个字段的 JSON 对象。");
        }
        ObjectNode request = mapper.createObjectNode().put("templateId", templateId)
                .put("instId", instId.substring(0, instId.length() - "-SWAP".length()))
                .put("bar", bar)
                .put("bars", Math.max(1000, QuantBacktestRequest.minimumBars(templateId, bar)));
        if (raw != null) request.set("parameters", raw);
        try {
            JsonNode normalized = QuantBacktestRequest.parse(request, mapper).payload()
                    .path("parameters");
            return (ObjectNode) mapper.readTree(normalized.toString());
        } catch (ResponseStatusException exception) {
            throw bad("冻结策略参数无效：" + exception.getReason());
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private QuantStrategyLifecycle.AdmissionCriteria parseCriteria(JsonNode node) {
        if (node == null || node.isNull()) node = mapper.createObjectNode();
        if (!node.isObject()) throw bad("准入条件必须是 JSON 对象。");
        node.fieldNames().forEachRemaining(field -> {
            if (!QuantStrategyLifecycle.CRITERIA_FIELDS.contains(field)) {
                throw bad("不支持的准入条件字段：" + field + "。");
            }
        });
        boolean liveProhibited = bool(node, "livePromotionProhibited", true);
        if (!liveProhibited) throw bad("冻结准入条件必须继续禁止实盘晋级。");
        return new QuantStrategyLifecycle.AdmissionCriteria(
                bool(node, "requireResearch", true),
                bool(node, "requireOutsideSample", true),
                bool(node, "requireCostStress", true),
                bool(node, "requireRiskPolicy", true),
                bool(node, "requireCandidateReview", true),
                bool(node, "requireDemoRisk", true),
                bool(node, "requireObservationMinimum", true),
                bool(node, "requireReconciliation", true),
                true);
    }

    private ObjectNode criteriaNode(QuantStrategyLifecycle.AdmissionCriteria criteria) {
        return mapper.createObjectNode()
                .put("requireResearch", criteria.requireResearch())
                .put("requireOutsideSample", criteria.requireOutsideSample())
                .put("requireCostStress", criteria.requireCostStress())
                .put("requireRiskPolicy", criteria.requireRiskPolicy())
                .put("requireCandidateReview", criteria.requireCandidateReview())
                .put("requireDemoRisk", criteria.requireDemoRisk())
                .put("requireObservationMinimum", criteria.requireObservationMinimum())
                .put("requireReconciliation", criteria.requireReconciliation())
                .put("livePromotionProhibited", criteria.livePromotionProhibited());
    }

    private QuantStrategyLifecycle.AdmissionEvidence parseEvidence(JsonNode node) {
        if (node == null || node.isNull()) node = mapper.createObjectNode();
        if (!node.isObject()) throw bad("变更证据必须是 JSON 对象。");
        node.fieldNames().forEachRemaining(field -> {
            if (!QuantStrategyLifecycle.EVIDENCE_FIELDS.contains(field)) {
                throw bad("不支持的变更证据字段：" + field + "。");
            }
        });
        boolean live = bool(node, "liveTradingApproved", false);
        if (live) throw bad("第 28 项不得批准或开通实盘。");
        return new QuantStrategyLifecycle.AdmissionEvidence(
                bool(node, "researchPassed", false),
                bool(node, "outsideSamplePassed", false),
                bool(node, "costStressPassed", false),
                bool(node, "riskPolicyPassed", false),
                bool(node, "candidateReviewPassed", false),
                bool(node, "demoRiskApproved", false),
                bool(node, "observationMinimumMet", false),
                bool(node, "reconciliationPassed", false),
                false);
    }

    private ObjectNode evidenceNode(QuantStrategyLifecycle.AdmissionEvidence evidence) {
        return mapper.createObjectNode()
                .put("researchPassed", evidence.researchPassed())
                .put("outsideSamplePassed", evidence.outsideSamplePassed())
                .put("costStressPassed", evidence.costStressPassed())
                .put("riskPolicyPassed", evidence.riskPolicyPassed())
                .put("candidateReviewPassed", evidence.candidateReviewPassed())
                .put("demoRiskApproved", evidence.demoRiskApproved())
                .put("observationMinimumMet", evidence.observationMinimumMet())
                .put("reconciliationPassed", evidence.reconciliationPassed())
                .put("liveTradingApproved", evidence.liveTradingApproved());
    }

    private static boolean bool(JsonNode node, String field, boolean fallback) {
        JsonNode value = node.get(field);
        if (value == null) return fallback;
        if (!value.isBoolean()) throw bad(field + " 必须是布尔值。");
        return value.booleanValue();
    }

    private static String digest(JsonNode node) {
        return QuantResearchDigest.sha256(QuantResearchDigest.canonical(node));
    }

    private static String write(JsonNode node) {
        if (node == null || node.isNull()) return "null";
        return node.toString();
    }

    private JsonNode parseObject(String value, String label) {
        try {
            JsonNode parsed = mapper.readTree(value);
            if (parsed == null || !parsed.isObject()) throw new IllegalArgumentException();
            return parsed;
        } catch (Exception exception) {
            throw conflict(label + "不是有效 JSON 对象，冻结版本完整性校验失败。");
        }
    }

    private static String actor(String value) {
        if (value == null || value.isBlank() || value.length() > 128
                || value.chars().anyMatch(character -> character < 32)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "缺少可审计的登录主体。");
        }
        return value.trim();
    }

    private static String requestId(JsonNode input, String field) {
        String value = input.path(field).asText("");
        if (value.length() < 8 || value.length() > 80
                || !value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{7,79}")) {
            throw bad(field + " 必须是 8 至 80 位幂等键，仅支持字母、数字和 . _ : -。");
        }
        return value;
    }

    private static String uuid(JsonNode input, String field) {
        String value = input.path(field).asText("");
        try {
            return UUID.fromString(value).toString();
        } catch (IllegalArgumentException exception) {
            throw bad(field + " 必须是 UUID。");
        }
    }

    private static String text(JsonNode input, String field, int min, int max) {
        String value = input.path(field).asText("");
        if (value.isBlank() || value.length() < min || value.length() > max
                || value.chars().anyMatch(character -> character < 32)) {
            throw bad(field + " 长度必须在 " + min + " 至 " + max + " 之间且不含控制字符。");
        }
        return value.trim();
    }

    private static String reason(JsonNode input) {
        String value = text(input, "reason", 4, 500).replaceAll("\\s+", " ");
        if (value.length() < 4) throw bad("reason 至少需要 4 个字符。");
        return value;
    }

    private static String evidence(JsonNode input, String field) {
        return text(input, field, 1, 120);
    }

    private static long nonNegativeLong(JsonNode input, String field) {
        JsonNode value = input.get(field);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()
                || value.longValue() < 0) {
            throw bad(field + " 必须是非负整数。");
        }
        return value.longValue();
    }

    private static Instant instant(JsonNode input, String field) {
        try {
            return Instant.parse(input.path(field).asText(""));
        } catch (RuntimeException exception) {
            throw bad(field + " 必须是 ISO-8601 UTC 时间。");
        }
    }

    private static Long budgetEnd(JsonNode value) {
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw bad("researchBudgetEndsAt 必须是 ISO-8601 UTC 时间。");
        try {
            return Instant.parse(value.asText()).toEpochMilli();
        } catch (RuntimeException exception) {
            throw bad("researchBudgetEndsAt 必须是 ISO-8601 UTC 时间。");
        }
    }

    private static QuantStrategyLifecycle.State target(JsonNode value) {
        String state = value == null ? "" : value.asText("");
        QuantStrategyLifecycle.State parsed = QuantStrategyLifecycle.State.parse(state);
        if (parsed == null) throw bad("targetState 不是有效的生命周期状态。");
        return parsed;
    }

    private static QuantStrategyLifecycle.State state(String value) {
        QuantStrategyLifecycle.State parsed = QuantStrategyLifecycle.State.parse(value);
        if (parsed == null) throw new IllegalStateException("持久化生命周期状态无效：" + value);
        return parsed;
    }

    private static QuantStrategyLifecycle.State stateOrNull(String value) {
        return value == null || value.isBlank() ? null : state(value);
    }

    private static void requireRevision(QuantStrategyLifecycleRepository.LifecycleRow lifecycle,
                                        long expectedRevision) {
        if (lifecycle.revision() != expectedRevision) {
            throw conflict("生命周期 revision 已过期：期望 " + expectedRevision
                    + "，当前 " + lifecycle.revision() + "，请刷新后重试。");
        }
    }

    private static void requireTransition(QuantStrategyLifecycle.State from,
                                          QuantStrategyLifecycle.State target,
                                          QuantStrategyLifecycle.State pausedFrom) {
        if (!QuantStrategyLifecycle.transitionAllowed(from, target, pausedFrom)) {
            List<String> allowed = QuantStrategyLifecycle.targets(from, pausedFrom).stream()
                    .map(Enum::name).toList();
            throw conflict("不允许从 " + from.name() + " 跳级或回退到 " + target.name()
                    + "；当前允许：" + String.join("、", allowed) + "。");
        }
    }

    private static void requireAdmission(QuantStrategyLifecycle.State target,
                                         QuantStrategyLifecycle.AdmissionCriteria criteria,
                                         QuantStrategyLifecycle.AdmissionEvidence evidence) {
        List<String> missing = QuantStrategyLifecycle.missingAdmission(
                target, criteria, evidence);
        if (!missing.isEmpty()) {
            throw conflict(QuantStrategyLifecycle.gateFailureMessage(target, missing));
        }
    }

    private void requireEnabled() {
        if (!properties.isEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "策略生命周期控制面未启用；既有策略、账户和页面保持不变。");
        }
    }

    private static void requireFields(JsonNode input, Set<String> fields, String label) {
        if (input == null || !input.isObject()) throw bad(label + "请求必须是 JSON 对象。");
        input.fieldNames().forEachRemaining(field -> {
            if (!fields.contains(field)) throw bad(label + "不支持字段：" + field + "。");
        });
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private static ResponseStatusException notFound(String message) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, message);
    }

    private record VerifiedVersion(QuantStrategyLifecycleRepository.VersionRow row,
                                   JsonNode parameters,
                                   QuantStrategyLifecycle.AdmissionCriteria criteria) { }

    private record EvidenceBundle(QuantStrategyLifecycle.AdmissionEvidence evidence,
                                  ObjectNode snapshot, String digest,
                                  ObjectNode manualReview) { }

    private record ResolvedEvidence(String sourceVersion, String accountId, String sessionId,
                                    String dataSnapshotJson, String verdict, long expiresAtMs,
                                    String dataSnapshotDigest, String sourceSnapshotJson,
                                    String payloadJson) { }

    private record Created(QuantStrategyLifecycleRepository.VersionRow version, String eventId) { }

    private record PreviewCreated(QuantStrategyLifecycleRepository.PreviewRow row) { }

    private record TransitionResult(QuantStrategyLifecycleRepository.EventRow event) { }

    private record RenewalResult(QuantStrategyLifecycleRepository.RenewalRow renewal,
                                 QuantStrategyLifecycleRepository.LifecycleRow lifecycle) { }
}
