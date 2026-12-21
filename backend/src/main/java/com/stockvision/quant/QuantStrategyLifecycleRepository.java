package com.stockvision.quant;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class QuantStrategyLifecycleRepository {
    record VersionRow(String versionId, String requestId, String creationRequestDigest,
                      String strategyKey, int versionNo, String displayName, String templateId,
                      String instId, String bar, String parametersJson, String strategyDigest,
                      String contentDigest, String admissionJson, String admissionDigest,
                      String evidenceTaskId, Long researchBudgetEndsAtMs, long frozenAtMs,
                      String createdBy) { }

    record LifecycleRow(String versionId, String state, long revision, String pausedFromState,
                        Long observationStartedAtMs, Long researchBudgetEndsAtMs,
                        int budgetRenewalCount, long updatedAtMs, String updatedBy, String reason,
                        String lastEventId) { }

    record PreviewRow(String previewId, String versionId, String fromState, String targetState,
                      long expectedRevision, String actor, String reason, String evidenceTaskId,
                      String evidenceJson, String evidenceDigest, String requestDigest,
                      long createdAtMs, long expiresAtMs, Long consumedAtMs,
                      String consumedByRequestId, String eventId) { }

    record EventRow(String eventId, String versionId, String requestId, String eventType,
                    String fromState, String toState, long fromRevision, long toRevision,
                    String actor, String reason, String evidenceTaskId, String evidenceDigest,
                    int versionNo, String contentDigest, String admissionDigest, long occurredAtMs,
                    String previewId, String detailsJson) { }

    record RenewalRow(String renewalId, String versionId, String requestId, String requestDigest,
                      String actor, String reason, String evidenceTaskId, Long previousEndMs,
                      long newEndMs, long renewedAtMs, String lifecycleState,
                      long lifecycleRevision) { }

    record BindingRow(String environment, String sessionId, String accountId, String versionId,
                      String boundBy, long boundAtMs, String bindingStatus,
                      String managementClass, String bindingDigest, Long effectiveRevision) { }

    record BoundaryRow(String boundaryId, String versionId, String environment,
                       String sessionId, String accountId, String state,
                       long effectiveRevision, long effectiveAtMs, boolean riskBlocked,
                       String actor, String reason, String status, Long reconciledAtMs,
                       String detailsJson) { }

    record EvidenceRow(String evidenceId, String versionId, String kind, String sourceType,
                       String sourceId, String sourceVersion, String accountId, String sessionId,
                       String templateId, String instId, String bar, String parametersDigest,
                       String strategyDigest, String dataSnapshotDigest, String dataSnapshotJson,
                       String verdict, long issuedAtMs, long expiresAtMs, String payloadJson,
                       String evidenceDigest, String createdBy, long createdAtMs) { }

    record ManualReviewRow(String reviewId, String versionId, String requestId,
                           long expectedRevision, String decision, String reviewer,
                           String reason, String confirmedVersionId, String contentDigest,
                           String admissionDigest, String evidenceBundleDigest,
                           String reviewDigest, long createdAtMs) { }

    record SessionFacts(String accountId, String templateId, String instId, String bar,
                        String parametersJson, long createdAtMs) { }

    private final JdbcTemplate jdbc;

    QuantStrategyLifecycleRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void insertVersion(VersionRow row) {
        jdbc.update("""
                INSERT INTO quant_strategy_version
                (version_id,request_id,creation_request_digest,strategy_key,version_no,display_name,
                 template_id,inst_id,bar,parameters_json,strategy_digest,content_digest,
                 admission_json,admission_digest,evidence_task_id,research_budget_ends_at_ms,
                 frozen_at_ms,created_by)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, row.versionId(), row.requestId(), row.creationRequestDigest(), row.strategyKey(),
                row.versionNo(), row.displayName(), row.templateId(), row.instId(), row.bar(),
                row.parametersJson(), row.strategyDigest(), row.contentDigest(), row.admissionJson(),
                row.admissionDigest(), row.evidenceTaskId(), row.researchBudgetEndsAtMs(),
                row.frozenAtMs(), row.createdBy());
    }

    Optional<VersionRow> version(String versionId) {
        if (versionId == null || versionId.isBlank()) return Optional.empty();
        return jdbc.query("SELECT * FROM quant_strategy_version WHERE version_id=?",
                QuantStrategyLifecycleRepository::versionRow, versionId).stream().findFirst();
    }

    Optional<VersionRow> versionByRequestId(String requestId) {
        return jdbc.query("SELECT * FROM quant_strategy_version WHERE request_id=?",
                QuantStrategyLifecycleRepository::versionRow, requestId).stream().findFirst();
    }

    List<VersionRow> versions(String strategyKey, int limit) {
        String sql = """
                SELECT * FROM quant_strategy_version
                WHERE (? IS NULL OR strategy_key=?)
                ORDER BY frozen_at_ms DESC, strategy_key ASC, version_no DESC
                LIMIT ?
                """;
        String key = strategyKey == null || strategyKey.isBlank() ? null : strategyKey;
        return jdbc.query(sql, QuantStrategyLifecycleRepository::versionRow, key, key, limit);
    }

    int nextVersionNo(String strategyKey) {
        Integer value = jdbc.queryForObject("""
                SELECT COALESCE(MAX(version_no),0)+1 FROM quant_strategy_version WHERE strategy_key=?
                """, Integer.class, strategyKey);
        return value == null ? 1 : value;
    }

    void insertLifecycle(LifecycleRow row) {
        jdbc.update("""
                INSERT INTO quant_strategy_lifecycle
                (version_id,state,revision,paused_from_state,observation_started_at_ms,
                 research_budget_ends_at_ms,budget_renewal_count,updated_at_ms,updated_by,reason,
                 last_event_id)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """, row.versionId(), row.state(), row.revision(), row.pausedFromState(),
                row.observationStartedAtMs(), row.researchBudgetEndsAtMs(), row.budgetRenewalCount(),
                row.updatedAtMs(), row.updatedBy(), row.reason(), row.lastEventId());
    }

    Optional<LifecycleRow> lifecycle(String versionId) {
        return jdbc.query("SELECT * FROM quant_strategy_lifecycle WHERE version_id=?",
                QuantStrategyLifecycleRepository::lifecycleRow, versionId).stream().findFirst();
    }

    Optional<LifecycleRow> lifecycleForUpdate(String versionId) {
        return jdbc.query("SELECT * FROM quant_strategy_lifecycle WHERE version_id=? FOR UPDATE",
                QuantStrategyLifecycleRepository::lifecycleRow, versionId).stream().findFirst();
    }

    int updateLifecycle(String versionId, String expectedState, long expectedRevision,
                        String targetState, long targetRevision, String pausedFromState,
                        Long observationStartedAtMs, String actor, String reason,
                        String eventId, long atMs) {
        return jdbc.update("""
                UPDATE quant_strategy_lifecycle
                SET state=?,revision=?,paused_from_state=?,observation_started_at_ms=?,
                    updated_at_ms=?,updated_by=?,reason=?,last_event_id=?
                WHERE version_id=? AND state=? AND revision=?
                """, targetState, targetRevision, pausedFromState, observationStartedAtMs,
                atMs, actor, reason, eventId, versionId, expectedState, expectedRevision);
    }

    void insertPreview(PreviewRow row) {
        jdbc.update("""
                INSERT INTO quant_strategy_lifecycle_preview
                (preview_id,version_id,from_state,target_state,expected_revision,actor,reason,
                 evidence_task_id,evidence_json,evidence_digest,request_digest,created_at_ms,
                 expires_at_ms,consumed_at_ms,consumed_by_request_id,event_id)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, row.previewId(), row.versionId(), row.fromState(), row.targetState(),
                row.expectedRevision(), row.actor(), row.reason(), row.evidenceTaskId(),
                row.evidenceJson(), row.evidenceDigest(), row.requestDigest(), row.createdAtMs(),
                row.expiresAtMs(), row.consumedAtMs(), row.consumedByRequestId(), row.eventId());
    }

    Optional<PreviewRow> previewForUpdate(String previewId) {
        return jdbc.query("""
                SELECT * FROM quant_strategy_lifecycle_preview WHERE preview_id=? FOR UPDATE
                """, QuantStrategyLifecycleRepository::previewRow, previewId).stream().findFirst();
    }

    int consumePreview(String previewId, String requestId, String eventId, long atMs) {
        return jdbc.update("""
                UPDATE quant_strategy_lifecycle_preview
                SET consumed_at_ms=?,consumed_by_request_id=?,event_id=?
                WHERE preview_id=? AND consumed_at_ms IS NULL AND event_id IS NULL
                """, atMs, requestId, eventId, previewId);
    }

    void insertEvent(EventRow row) {
        jdbc.update("""
                INSERT INTO quant_strategy_lifecycle_event
                (event_id,version_id,request_id,event_type,from_state,to_state,from_revision,
                 to_revision,actor,reason,evidence_task_id,evidence_digest,version_no,content_digest,
                 admission_digest,occurred_at_ms,preview_id,details_json)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, row.eventId(), row.versionId(), row.requestId(), row.eventType(),
                row.fromState(), row.toState(), row.fromRevision(), row.toRevision(), row.actor(),
                row.reason(), row.evidenceTaskId(), row.evidenceDigest(), row.versionNo(),
                row.contentDigest(), row.admissionDigest(), row.occurredAtMs(), row.previewId(),
                row.detailsJson());
    }

    Optional<EventRow> eventByRequestId(String requestId) {
        return jdbc.query("SELECT * FROM quant_strategy_lifecycle_event WHERE request_id=?",
                QuantStrategyLifecycleRepository::eventRow, requestId).stream().findFirst();
    }

    List<EventRow> events(String versionId) {
        return jdbc.query("""
                SELECT * FROM quant_strategy_lifecycle_event WHERE version_id=? ORDER BY id
                """, QuantStrategyLifecycleRepository::eventRow, versionId);
    }

    void insertRenewal(RenewalRow row) {
        jdbc.update("""
                INSERT INTO quant_strategy_budget_renewal
                (renewal_id,version_id,request_id,request_digest,actor,reason,evidence_task_id,
                 previous_end_ms,new_end_ms,renewed_at_ms,lifecycle_state,lifecycle_revision)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """, row.renewalId(), row.versionId(), row.requestId(), row.requestDigest(), row.actor(),
                row.reason(), row.evidenceTaskId(), row.previousEndMs(), row.newEndMs(),
                row.renewedAtMs(), row.lifecycleState(), row.lifecycleRevision());
    }

    Optional<RenewalRow> renewalByRequestId(String requestId) {
        return jdbc.query("SELECT * FROM quant_strategy_budget_renewal WHERE request_id=?",
                QuantStrategyLifecycleRepository::renewalRow, requestId).stream().findFirst();
    }

    List<RenewalRow> renewals(String versionId) {
        return jdbc.query("""
                SELECT * FROM quant_strategy_budget_renewal
                WHERE version_id=? ORDER BY renewed_at_ms,renewal_id
                """, QuantStrategyLifecycleRepository::renewalRow, versionId);
    }

    int updateBudget(String versionId, long expectedRevision, long newEndMs, String actor,
                     String reason, String eventId, long atMs) {
        return jdbc.update("""
                UPDATE quant_strategy_lifecycle
                SET research_budget_ends_at_ms=?,budget_renewal_count=budget_renewal_count+1,
                    updated_at_ms=?,updated_by=?,reason=?,last_event_id=?
                WHERE version_id=? AND revision=?
                """, newEndMs, atMs, actor, reason, eventId, versionId, expectedRevision);
    }

    void bindSession(BindingRow row) {
        jdbc.update("""
                INSERT INTO quant_strategy_lifecycle_session
                (environment,session_id,account_id,version_id,bound_by,bound_at_ms,
                 binding_status,management_class,binding_digest,effective_revision)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, row.environment(), row.sessionId(), row.accountId(), row.versionId(),
                row.boundBy(), row.boundAtMs(), row.bindingStatus(), row.managementClass(),
                row.bindingDigest(), row.effectiveRevision());
    }

    Optional<BindingRow> binding(String environment, String sessionId) {
        return jdbc.query("""
                SELECT * FROM quant_strategy_lifecycle_session
                WHERE environment=? AND session_id=?
                """, (row, index) -> new BindingRow(row.getString("environment"),
                row.getString("session_id"), row.getString("account_id"),
                row.getString("version_id"), row.getString("bound_by"),
                row.getLong("bound_at_ms"),
                row.getString("binding_status") == null ? "LEGACY_UNVERIFIED" : row.getString("binding_status"),
                row.getString("management_class") == null ? "LEGACY_UNVERIFIED" : row.getString("management_class"),
                row.getString("binding_digest"),
                nullableLong(row.getObject("effective_revision"))), environment, sessionId)
                .stream().findFirst();
    }

    List<BindingRow> bindings(String versionId) {
        return jdbc.query("""
                SELECT * FROM quant_strategy_lifecycle_session
                WHERE version_id=? ORDER BY bound_at_ms,session_id
                """, (row, index) -> new BindingRow(row.getString("environment"),
                row.getString("session_id"), row.getString("account_id"),
                row.getString("version_id"), row.getString("bound_by"),
                row.getLong("bound_at_ms"),
                row.getString("binding_status") == null ? "LEGACY_UNVERIFIED" : row.getString("binding_status"),
                row.getString("management_class") == null ? "LEGACY_UNVERIFIED" : row.getString("management_class"),
                row.getString("binding_digest"),
                nullableLong(row.getObject("effective_revision"))), versionId);
    }

    Optional<String> bindingAccount(String environment, String sessionId) {
        return binding(environment, sessionId).map(BindingRow::accountId);
    }

    Optional<String> sessionAccount(String environment, String sessionId) {
        if (!"DEMO".equals(environment) && !"REAL".equals(environment)) return Optional.empty();
        String sql = switch (environment) {
            case "DEMO" -> "SELECT account_id FROM quant_live_session WHERE session_id=?";
            case "REAL" -> "SELECT account_id FROM quant_real_live_session WHERE session_id=?";
            default -> "";
        };
        return jdbc.query(sql, (row, index) -> row.getString("account_id"), sessionId)
                .stream().findFirst();
    }

    Optional<SessionFacts> sessionFacts(String environment, String sessionId) {
        if (!"DEMO".equals(environment) && !"REAL".equals(environment)) return Optional.empty();
        String sql = switch (environment) {
            case "DEMO" -> """
                    SELECT account_id,template_id,inst_id,bar,parameters_json,created_at
                    FROM quant_live_session WHERE session_id=?
                    """;
            case "REAL" -> """
                    SELECT account_id,template_id,inst_id,bar,parameters_json,created_at
                    FROM quant_real_live_session WHERE session_id=?
                    """;
            default -> "";
        };
        return jdbc.query(sql, (row, index) -> new SessionFacts(
                row.getString("account_id"), row.getString("template_id"),
                row.getString("inst_id"), row.getString("bar"),
                row.getString("parameters_json"),
                row.getTimestamp("created_at").toInstant().toEpochMilli()), sessionId)
                .stream().findFirst();
    }

    long legacyCutoffMs() {
        Long value = jdbc.query("SELECT cutoff_at_ms FROM quant_strategy_legacy_scope WHERE scope_id=1",
                result -> result.next() ? result.getLong(1) : null);
        return value == null ? Long.MIN_VALUE : value;
    }

    void insertBoundaries(List<BoundaryRow> rows) {
        for (BoundaryRow row : rows) {
            jdbc.update("""
                    INSERT INTO quant_strategy_risk_boundary
                    (boundary_id,version_id,environment,session_id,account_id,state,
                     effective_revision,effective_at_ms,risk_blocked,actor,reason,status,
                     reconciled_at_ms,details_json)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    ON DUPLICATE KEY UPDATE boundary_id=boundary_id
                    """, row.boundaryId(), row.versionId(), row.environment(), row.sessionId(),
                    row.accountId(), row.state(), row.effectiveRevision(), row.effectiveAtMs(),
                    row.riskBlocked(), row.actor(), row.reason(), row.status(),
                    row.reconciledAtMs(), row.detailsJson());
        }
    }

    Optional<BoundaryRow> latestBoundary(String environment, String sessionId) {
        return jdbc.query("""
                SELECT * FROM quant_strategy_risk_boundary
                WHERE environment=? AND session_id=?
                ORDER BY effective_revision DESC, effective_at_ms DESC LIMIT 1
                """, QuantStrategyLifecycleRepository::boundaryRow, environment, sessionId)
                .stream().findFirst();
    }

    List<BoundaryRow> boundaries(String versionId) {
        return jdbc.query("""
                SELECT * FROM quant_strategy_risk_boundary
                WHERE version_id=? ORDER BY effective_revision, effective_at_ms, session_id
                """, QuantStrategyLifecycleRepository::boundaryRow, versionId);
    }

    void insertEvidence(EvidenceRow row) {
        jdbc.update("""
                INSERT INTO quant_strategy_admission_evidence
                (evidence_id,version_id,kind,source_type,source_id,source_version,account_id,
                 session_id,template_id,inst_id,bar,parameters_digest,strategy_digest,
                 data_snapshot_digest,data_snapshot_json,verdict,issued_at_ms,expires_at_ms,
                 payload_json,evidence_digest,created_by,created_at_ms)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, row.evidenceId(), row.versionId(), row.kind(), row.sourceType(),
                row.sourceId(), row.sourceVersion(), row.accountId(), row.sessionId(),
                row.templateId(), row.instId(), row.bar(), row.parametersDigest(),
                row.strategyDigest(), row.dataSnapshotDigest(), row.dataSnapshotJson(),
                row.verdict(), row.issuedAtMs(), row.expiresAtMs(), row.payloadJson(),
                row.evidenceDigest(), row.createdBy(), row.createdAtMs());
    }

    Optional<EvidenceRow> evidence(String evidenceId) {
        return jdbc.query("SELECT * FROM quant_strategy_admission_evidence WHERE evidence_id=?",
                QuantStrategyLifecycleRepository::evidenceRow, evidenceId).stream().findFirst();
    }

    List<EvidenceRow> evidenceForVersion(String versionId) {
        return jdbc.query("""
                SELECT * FROM quant_strategy_admission_evidence
                WHERE version_id=? ORDER BY created_at_ms, evidence_id
                """, QuantStrategyLifecycleRepository::evidenceRow, versionId);
    }

    Optional<EvidenceRow> evidenceBySource(String versionId, String kind, String sourceType,
                                           String sourceId) {
        return jdbc.query("""
                SELECT * FROM quant_strategy_admission_evidence
                WHERE version_id=? AND kind=? AND source_type=? AND source_id=?
                """, QuantStrategyLifecycleRepository::evidenceRow, versionId, kind,
                sourceType, sourceId).stream().findFirst();
    }

    void insertManualReview(ManualReviewRow row) {
        jdbc.update("""
                INSERT INTO quant_strategy_manual_review
                (review_id,version_id,request_id,expected_revision,decision,reviewer,reason,
                 confirmed_version_id,content_digest,admission_digest,evidence_bundle_digest,
                 review_digest,created_at_ms)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, row.reviewId(), row.versionId(), row.requestId(), row.expectedRevision(),
                row.decision(), row.reviewer(), row.reason(), row.confirmedVersionId(),
                row.contentDigest(), row.admissionDigest(), row.evidenceBundleDigest(),
                row.reviewDigest(), row.createdAtMs());
    }

    Optional<ManualReviewRow> manualReviewByRequestId(String requestId) {
        return jdbc.query("SELECT * FROM quant_strategy_manual_review WHERE request_id=?",
                QuantStrategyLifecycleRepository::reviewRow, requestId).stream().findFirst();
    }

    List<ManualReviewRow> manualReviews(String versionId) {
        return jdbc.query("""
                SELECT * FROM quant_strategy_manual_review
                WHERE version_id=? ORDER BY created_at_ms, review_id
                """, QuantStrategyLifecycleRepository::reviewRow, versionId);
    }

    private static VersionRow versionRow(java.sql.ResultSet row, int number) throws java.sql.SQLException {
        long budget = row.getLong("research_budget_ends_at_ms");
        return new VersionRow(row.getString("version_id"), row.getString("request_id"),
                row.getString("creation_request_digest"), row.getString("strategy_key"),
                row.getInt("version_no"), row.getString("display_name"), row.getString("template_id"),
                row.getString("inst_id"), row.getString("bar"), row.getString("parameters_json"),
                row.getString("strategy_digest"), row.getString("content_digest"),
                row.getString("admission_json"), row.getString("admission_digest"),
                row.getString("evidence_task_id"), row.wasNull() ? null : budget,
                row.getLong("frozen_at_ms"), row.getString("created_by"));
    }

    private static LifecycleRow lifecycleRow(java.sql.ResultSet row, int number)
            throws java.sql.SQLException {
        long observation = row.getLong("observation_started_at_ms");
        Long observationValue = row.wasNull() ? null : observation;
        long budget = row.getLong("research_budget_ends_at_ms");
        Long budgetValue = row.wasNull() ? null : budget;
        return new LifecycleRow(row.getString("version_id"), row.getString("state"),
                row.getLong("revision"), row.getString("paused_from_state"), observationValue,
                budgetValue, row.getInt("budget_renewal_count"), row.getLong("updated_at_ms"),
                row.getString("updated_by"), row.getString("reason"), row.getString("last_event_id"));
    }

    private static PreviewRow previewRow(java.sql.ResultSet row, int number)
            throws java.sql.SQLException {
        long consumed = row.getLong("consumed_at_ms");
        Long consumedValue = row.wasNull() ? null : consumed;
        return new PreviewRow(row.getString("preview_id"), row.getString("version_id"),
                row.getString("from_state"), row.getString("target_state"),
                row.getLong("expected_revision"), row.getString("actor"), row.getString("reason"),
                row.getString("evidence_task_id"), row.getString("evidence_json"),
                row.getString("evidence_digest"), row.getString("request_digest"),
                row.getLong("created_at_ms"), row.getLong("expires_at_ms"), consumedValue,
                row.getString("consumed_by_request_id"), row.getString("event_id"));
    }

    private static EventRow eventRow(java.sql.ResultSet row, int number) throws java.sql.SQLException {
        return new EventRow(row.getString("event_id"), row.getString("version_id"),
                row.getString("request_id"), row.getString("event_type"),
                row.getString("from_state"), row.getString("to_state"),
                row.getLong("from_revision"), row.getLong("to_revision"),
                row.getString("actor"), row.getString("reason"),
                row.getString("evidence_task_id"), row.getString("evidence_digest"),
                row.getInt("version_no"),
                row.getString("content_digest"), row.getString("admission_digest"),
                row.getLong("occurred_at_ms"), row.getString("preview_id"),
                row.getString("details_json"));
    }

    private static RenewalRow renewalRow(java.sql.ResultSet row, int number)
            throws java.sql.SQLException {
        long previous = row.getLong("previous_end_ms");
        Long previousValue = row.wasNull() ? null : previous;
        return new RenewalRow(row.getString("renewal_id"), row.getString("version_id"),
                row.getString("request_id"), row.getString("request_digest"),
                row.getString("actor"), row.getString("reason"),
                row.getString("evidence_task_id"), previousValue,
                row.getLong("new_end_ms"), row.getLong("renewed_at_ms"),
                row.getString("lifecycle_state"), row.getLong("lifecycle_revision"));
    }

    private static BoundaryRow boundaryRow(java.sql.ResultSet row, int number)
            throws java.sql.SQLException {
        return new BoundaryRow(row.getString("boundary_id"), row.getString("version_id"),
                row.getString("environment"), row.getString("session_id"),
                row.getString("account_id"), row.getString("state"),
                row.getLong("effective_revision"), row.getLong("effective_at_ms"),
                row.getBoolean("risk_blocked"), row.getString("actor"), row.getString("reason"),
                row.getString("status"), nullableLong(row.getObject("reconciled_at_ms")),
                row.getString("details_json"));
    }

    private static EvidenceRow evidenceRow(java.sql.ResultSet row, int number)
            throws java.sql.SQLException {
        return new EvidenceRow(row.getString("evidence_id"), row.getString("version_id"),
                row.getString("kind"), row.getString("source_type"),
                row.getString("source_id"), row.getString("source_version"),
                row.getString("account_id"), row.getString("session_id"),
                row.getString("template_id"), row.getString("inst_id"), row.getString("bar"),
                row.getString("parameters_digest"), row.getString("strategy_digest"),
                row.getString("data_snapshot_digest"), row.getString("data_snapshot_json"),
                row.getString("verdict"), row.getLong("issued_at_ms"),
                row.getLong("expires_at_ms"), row.getString("payload_json"),
                row.getString("evidence_digest"), row.getString("created_by"),
                row.getLong("created_at_ms"));
    }

    private static ManualReviewRow reviewRow(java.sql.ResultSet row, int number)
            throws java.sql.SQLException {
        return new ManualReviewRow(row.getString("review_id"), row.getString("version_id"),
                row.getString("request_id"), row.getLong("expected_revision"),
                row.getString("decision"), row.getString("reviewer"), row.getString("reason"),
                row.getString("confirmed_version_id"), row.getString("content_digest"),
                row.getString("admission_digest"), row.getString("evidence_bundle_digest"),
                row.getString("review_digest"), row.getLong("created_at_ms"));
    }

    private static Long nullableLong(Object value) {
        return value == null ? null : ((Number) value).longValue();
    }
}
